#!/usr/bin/env python3
"""
Produce reference logits and greedy tokens from the Python SkyTNT midi-model
(tv2o-medium) for a fixed set of prompts, as a JSON fixture for the Java parity
test SkyTntReferenceParityTest (studio/compose).

The reference is the original SkyTNT implementation, not a re-derivation of it:
the script imports MIDIModel and the V2 tokenizer from a checkout of the SkyTNT
midi-model repository (https://github.com/SkyTNT/midi-model), loads the
published weights in float32, and runs a deterministic greedy decode that
follows MIDIModel.generate exactly except that it takes the argmax of the
masked logits instead of sampling:

  * the prompt rows are summed-embedded and run through ``net``; the hidden
    state of the last row starts each new event;
  * ``net_token`` is run on that hidden state (step 0) and on the embeddings of
    the tokens chosen so far (steps > 0), and ``lm_head`` gives the logits;
  * step 0 allows every event-type token plus EOS; step i > 0 allows the values
    of the event's (i-1)-th parameter; the event ends after its last parameter,
    and generation ends on EOS or after --max-new-events events.

The full sequence is recomputed at every step (no KV cache), so the reference
does not share any caching logic with the Java port it validates.

For every executed (event, step) the fixture records the raw, unmasked logits
for the union of the --top-logits largest values overall and the --top-logits
largest values among the step's valid tokens, together with the log-sum-exp of
the full vocabulary, the chosen token, and the margin between the best and the
second-best valid logit (a small margin warns that a tolerance-level difference
could flip the greedy choice).

Requires:
    pip install torch transformers safetensors huggingface_hub
    git clone https://github.com/SkyTNT/midi-model   (passed as --midi-model-repo)

Usage:
    python reference_skytnt_logits.py \\
        --midi-model-repo /path/to/midi-model \\
        --model skytnt/midi-model-tv2o-medium \\
        --output studio/compose/src/test/resources/midi/skytnt-reference.json

The same weights must be exported for the Java side with
extract_skytnt_weights.py; the parity test then reads both.
"""

import argparse
import json
import math
import os
import sys

DEFAULT_MODEL = "skytnt/midi-model-tv2o-medium"
DEFAULT_MAX_NEW_EVENTS = 4
DEFAULT_TOP_LOGITS = 32
MAX_TOKEN_SEQ = 8


def prompt_cases():
    """
    The fixed prompts, as rows of MAX_TOKEN_SEQ token ids (V2 vocabulary).

    Token ids: BOS=1; note=3, patch_change=4; time1 = 9 + beats, time2 = 137 + 16ths,
    duration = 153 + 16ths, track = 2201 + t, channel = 2329 + c, pitch = 2345 + p,
    velocity = 2473 + v, patch = 2601 + program.
    """
    bos = [1, 0, 0, 0, 0, 0, 0, 0]
    c4 = [3, 9, 137, 2201, 2329, 2345 + 60, 2473 + 80, 153 + 16]
    patch = [4, 9, 137, 2201, 2329, 2601 + 0, 0, 0]
    e4 = [3, 9 + 1, 137, 2201, 2329, 2345 + 64, 2473 + 80, 153 + 8]
    g4 = [3, 9 + 1, 137 + 8, 2201, 2329, 2345 + 67, 2473 + 72, 153 + 8]
    return [
        {"name": "bos", "prompt": [bos]},
        {"name": "bos_note", "prompt": [bos, c4]},
        {"name": "bos_patch_three_notes", "prompt": [bos, patch, c4, e4, g4]},
    ]


def load_reference(repo, model_id):
    """Import the SkyTNT implementation from ``repo`` and load ``model_id`` in float32."""
    import torch
    sys.path.insert(0, os.path.abspath(repo))
    try:
        from midi_model import MIDIModel
    except ImportError as e:
        print(f"Error: cannot import midi_model from {repo}: {e}")
        print("Clone https://github.com/SkyTNT/midi-model and pass it as --midi-model-repo.")
        sys.exit(1)

    model = MIDIModel.from_pretrained(model_id)
    model = model.to(dtype=torch.float32, device="cpu")
    model.eval()
    return model


def valid_ids(tokenizer, step, event_name):
    """The token ids MIDIModel.generate allows at ``step`` of an event named ``event_name``."""
    if step == 0:
        return list(tokenizer.event_ids.values()) + [tokenizer.eos_id]
    params = tokenizer.events[event_name]
    if step > len(params):
        return [tokenizer.pad_id]
    return list(tokenizer.parameter_ids[params[step - 1]])


def record_step(logits, ids, top):
    """Summarise one step's raw logits (a 1-D float tensor) for the fixture."""
    import torch
    allowed = torch.tensor(ids, dtype=torch.long)
    allowed_logits = logits[allowed]
    order = torch.argsort(allowed_logits, descending=True)
    chosen = int(allowed[order[0]])
    margin = (float(allowed_logits[order[0]] - allowed_logits[order[1]])
              if len(ids) > 1 else math.inf)

    keep = set(torch.topk(logits, top).indices.tolist())
    keep.update(int(allowed[i]) for i in order[:top].tolist())
    keep = sorted(keep)

    return chosen, {
        "logsumexp": float(torch.logsumexp(logits.double(), dim=0)),
        "chosen": chosen,
        "margin": margin if math.isfinite(margin) else None,
        "ids": keep,
        "values": [float(logits[i]) for i in keep],
    }


def greedy_reference(model, prompt, max_new_events, top):
    """Greedy-decode ``prompt`` and return the generated rows and per-step records."""
    import torch
    tokenizer = model.tokenizer
    rows = [list(r) for r in prompt]
    generated = []
    steps = []

    with torch.no_grad():
        for event in range(max_new_events):
            seq = torch.tensor([rows], dtype=torch.long)
            hidden = model.forward(seq)[:, -1]

            chosen_tokens = []
            event_name = None
            for step in range(MAX_TOKEN_SEQ):
                x = torch.tensor([chosen_tokens], dtype=torch.long) if chosen_tokens else None
                logits = model.forward_token(hidden, x)[0, -1].float()
                ids = valid_ids(tokenizer, step, event_name)
                chosen, record = record_step(logits, ids, top)
                record["event"] = event
                record["step"] = step
                steps.append(record)
                chosen_tokens.append(chosen)

                if step == 0:
                    if chosen == tokenizer.eos_id:
                        break
                    event_name = tokenizer.id_events[chosen]
                elif len(tokenizer.events[event_name]) == step:
                    break

            if chosen_tokens[0] == tokenizer.eos_id:
                break

            row = chosen_tokens + [tokenizer.pad_id] * (MAX_TOKEN_SEQ - len(chosen_tokens))
            rows.append(row)
            generated.append(row)

    return generated, steps


def main():
    parser = argparse.ArgumentParser(
        description="Produce SkyTNT reference logits and greedy tokens for the Java parity test")
    parser.add_argument("--midi-model-repo", required=True,
                        help="checkout of https://github.com/SkyTNT/midi-model")
    parser.add_argument("--model", default=DEFAULT_MODEL,
                        help="HuggingFace model id or local directory (default: %(default)s)")
    parser.add_argument("--output", required=True, help="fixture JSON file to write")
    parser.add_argument("--max-new-events", type=int, default=DEFAULT_MAX_NEW_EVENTS)
    parser.add_argument("--top-logits", type=int, default=DEFAULT_TOP_LOGITS)
    args = parser.parse_args()

    model = load_reference(args.midi_model_repo, args.model)

    cases = []
    for case in prompt_cases():
        generated, steps = greedy_reference(model, case["prompt"],
                                            args.max_new_events, args.top_logits)
        narrow = [s for s in steps if s["margin"] is not None and s["margin"] < 0.05]
        print(f"{case['name']}: {len(generated)} event(s), {len(steps)} step(s), "
              f"{len(narrow)} step(s) with a greedy margin below 0.05")
        cases.append({"name": case["name"], "prompt": case["prompt"],
                      "generated": generated, "steps": steps})

    fixture = {
        "model": args.model,
        "generator": "engine/ml/src/main/python/reference_skytnt_logits.py",
        "max_new_events": args.max_new_events,
        "top_logits": args.top_logits,
        "cases": cases,
    }

    os.makedirs(os.path.dirname(os.path.abspath(args.output)), exist_ok=True)
    with open(args.output, "w") as f:
        json.dump(fixture, f, indent=1)
    print(f"Wrote {args.output}")


if __name__ == "__main__":
    main()
