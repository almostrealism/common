# ML Scripts

Scripts for extracting model weights and generating reference data for comparison tests.

## Prerequisites

```bash
pip install torch numpy protobuf            # torch only for the .ckpt extractors
pip install safetensors ml_dtypes pytest    # for the safetensors core + its tests
```

`ml_dtypes` is what lets numpy read `bfloat16` safetensors; without it, fp32/fp16
checkpoints still load but a bf16 checkpoint raises a clear error.

## Generated Files

The `collections_pb2.py` file is **not checked into git** because it's generated code.
Every script that writes or reads protobuf shards needs it, including the reference
dumpers (`dump_same_references.py`, `dump_same_resampling_weights.py`,
`dump_sa3_dit_reference.py`, `dump_t5gemma_reference.py`).
Generate it from the proto definition (or run `generate_protobuf_python.sh`):

```bash
protoc --python_out=. --proto_path=../src/main/proto collections.proto
```

Or copy from Maven build output after running `mvn compile`:
```bash
cp ../target/generated-sources/protobuf/python/collections_pb2.py .
```

## Scripts

### safetensors_extractor.py (generalized core)

Reusable, model-agnostic engine for `.safetensors` -> StateDictionary extraction.
Has **no torch dependency**, so it and its tests run without PyTorch or model
weights. It exposes:

- `load_safetensors(path)` -> `dict[str, ndarray]` (upcasts bf16/fp16 -> fp32)
- `load_checkpoint(path, keys)` -> the same from either format: a `.pth`, `.pt`, `.ckpt` or
  `.bin` file goes to the restricted reader of `pytorch_checkpoint.py` below, any other to
  `load_safetensors`. `extract(...)` uses it, so an extractor accepts both
- `remap(state, rules)` -> applies an ordered list of `dict -> dict` rules; build
  them with `select_prefix`, `strip_prefix`, `rename_prefix`, `rename_regex`,
  `rule(match, rename, transform)`, `fold_weight_norm`, and `check_shapes`.
  `rename_weight_norm_parametrizations` gives the `parametrizations.weight.original0/1` names of
  newer weight-normalized checkpoints the `weight_g/weight_v` names `fold_weight_norm` expects
- `write_state_dictionary(state, out_dir)` / `read_state_dictionary(path)` -- the
  shared protobuf shard writer/reader (the torch-based extractors import the
  writer from here so there is a single implementation)
- `dump_reference_activations(stages, out_dir)` / `run_reference_stages(model, x)`
  -- per-stage reference dumps for the parity tests, written as the same protobuf
  shards through `write_state_dictionary` (so the `dump_*.py` scripts need the
  generated `collections_pb2.py` above); `read_state_dictionary` skips the `.json`
  metadata sidecars those scripts write beside the shards

A concrete extractor is a thin config that declares its remap rules and calls
`core.extract(...)` (see `extract_sa3_weights.py`).

### pytorch_checkpoint.py (pickled checkpoints)

Converts a pickled PyTorch checkpoint to a StateDictionary without PyTorch and without running
anything the file contains. Ordinary unpickling calls whatever functions a file names; this reader
resolves only the names a state dictionary of plain tensors needs, each to code of its own, and
refuses a file that names anything else. It reads one local file and never uses the network.

```bash
# What is in the file, and under which key are the weights?
python pytorch_checkpoint.py model.pth --list
# Convert the weights nested under state_dict:
python pytorch_checkpoint.py model.pth out/ --key state_dict --strip-prefix module. --fold-weight-norm
```

Tensors are written as `float32`, so an integer above 2^24 is rounded. Two kinds of file are
refused although they may be harmless: one that pickles other objects beside the weights (training
arguments, for example), and one in the container used before `torch.save` changed to zip archives.
Save the state dictionary again, alone, with a current release.

### extract_sa3_weights.py

Stable Audio 3 config over the generalized core. Extracts the diffusion
transformer, the embedded/standalone SAME autoencoder, or the conditioner
tensors (the learned prompt padding embedding and the duration projection that
`StableAudio3` loads; the T5Gemma prompt encoder itself is extracted separately
by `extract_t5gemma_weights.py`).

```bash
# DiT weights (what DiffusionTransformer loads):
python extract_sa3_weights.py model.safetensors out_dir --target dit
# Embedded autoencoder (strip the pretransform.model. prefix, fold weight-norm):
python extract_sa3_weights.py model.safetensors out_dir --target ae
# Standalone SAME-S/SAME-L repo (bare keys):
python extract_sa3_weights.py same.safetensors out_dir --target ae --ae-mode standalone
# Conditioner tensors (padding embedding + duration projection):
python extract_sa3_weights.py model.safetensors out_dir --target conditioner
# The medium model (stabilityai/stable-audio-3-medium, embedding SAME-L) has the same key
# names, so the same targets extract it. The shapes are checked by the Java model when it loads the
# extracted weights, against its own weight manifest (DiffusionTransformerConfig.weightShapes() and
# SAMEAutoEncoder.weightShapes()), which StableAudio3MediumCheckpointTest compares with the release.
```

### Tests

```bash
# Core + SA3 config tests (synthetic only; no torch, no weights):
python -m pytest test_safetensors_extractor.py -v
# Restricted reader for pickled checkpoints (synthetic files written by the tests):
python -m pytest test_pytorch_checkpoint.py -v
# Best-effort validation of the SA3 remap config against the REAL released key
# set (fetches only the safetensors header, never the weights). Skips cleanly
# when no Hugging Face token / network is available:
python -m pytest test_sa3_real_keys.py -v
```

### export_tokenizer.py

Converts a HuggingFace BPE `tokenizer.json` into the compact length-prefixed `ARTK` binary that
`engine/ml`'s `SentencePieceBPETokenizer` reads. A 256k-token vocabulary is tens of megabytes of
JSON that would be parsed again on every load, so the conversion happens once here, in
Python, into a format a `DataInputStream` can read with nothing else.

```bash
python export_tokenizer.py --tokenizer-dir /path/to/t5gemma-b-b-ul2 \
    --out /path/to/t5gemma-tokenizer.bin
```

`validate_pipeline` rejects any source tokenizer whose pipeline the Java reader does not reproduce
(an unsupported normalizer, pre-tokenizer, decoder or post-processor, BPE dropout, or an incomplete
byte-fallback vocabulary), so a mismatch fails here rather than silently producing wrong token ids
at inference time. See [Text Tokenization](../../../docs/internals/text-tokenization.md) for the
`ARTK` format and the full set of rules, and the module docstring for the byte-by-byte layout.

### extract_stable_audio_autoencoder.py

Primary extraction script. Downloads/loads a Stable Audio checkpoint and:
1. Exports weights to StateDictionary format (.pb files)
2. Generates layer-level reference outputs for encoder and decoder

```bash
python extract_stable_audio_autoencoder.py /path/to/model.ckpt /path/to/output_dir
```

**Outputs:**
- `weights/*.pb` - Model weights in StateDictionary format
- `reference/test_input.bin` - Test audio input
- `reference/encoder_output.bin` - Encoder output
- `reference/encoder_after_*.bin` - Encoder layer intermediates
- `reference/latent_input.bin` - Latent space input for decoder
- `reference/decoder_output.bin` - Decoder output
- `reference/decoder_after_*.bin` - Decoder layer intermediates

### dump_mdlm_reference.py

Writes the reference outputs of the released masked diffusion language model
(`kuleshov-group/mdlm-owt`) that `MaskedDiffusionParityTest` compares against: the
logits of a partly masked sequence, the SUBS log-probabilities, one ancestral
unmasking step with the uniform values it consumed, and the noise removal. It runs
the checkpoint's own model code; by default on the CPU in single precision, with
PyTorch equivalents of the two `flash_attn` functions that code imports.

```bash
python dump_mdlm_reference.py --model-dir /data/mdlm-owt --tokenizer /data/gpt2 --length 128
```

The output (about 80 MB) goes to the git-ignored
`../target/test-classes/mdlm-references`. See
`src/main/java/org/almostrealism/ml/mdlm/README.md` for the whole procedure.

### generate_block1_from_pb.py

Generates Block 1 sub-component reference outputs using extracted .pb weights.
Run this after `extract_stable_audio_autoencoder.py`.

```bash
python generate_block1_from_pb.py
```

**Outputs:**
- `reference/decoder_block1_after_snake.bin`
- `reference/decoder_block1_after_upsample.bin`
- `reference/decoder_block1_after_residual_N.bin`

### generate_residual_block_references.py

Generates granular residual block sub-component references for debugging.
Run this after `extract_stable_audio_autoencoder.py`.

```bash
python generate_residual_block_references.py
```

**Outputs:**
- `reference/decoder_block1_resN_input.bin`
- `reference/decoder_block1_resN_after_snake1.bin`
- `reference/decoder_block1_resN_after_conv1.bin`
- `reference/decoder_block1_resN_after_snake2.bin`
- `reference/decoder_block1_resN_after_conv2.bin`
- `reference/decoder_block1_resN_output.bin`

## Regenerating Stable Audio 3 (SAME) reference dumps

`dump_same_references.py` produces per-stage reference tensors for the SAME autoencoder
(`[uint32 count][float32...]` `.bin` files) that `SAMEResamplingParityTest` compares against.
Regenerating them needs no GPU, no `transformers` and no T5Gemma stack:

```bash
# Environment: CPU-only torch. Always use the CPU wheel index; the default index pulls
# gigabytes of GPU wheels even on a CPU-only machine.
python3 -m venv /tmp/sa3-venv && source /tmp/sa3-venv/bin/activate
pip install torch torchaudio --index-url https://download.pytorch.org/whl/cpu
pip install numpy safetensors einops huggingface_hub ml_dtypes

# Clone the upstream source and point the script at it with --sa3-src.
# Do NOT pip install the stable_audio_3 package: it pins torch and pulls a large
# dependency set the dump does not need.
git clone https://github.com/Stability-AI/stable-audio-3 /tmp/sa3-src

# Gated weights: needs a Hugging Face token with access (HF_TOKEN, or the token file
# under ~/.cache/huggingface). Downloads are cached under $HF_HOME.
python -c "from huggingface_hub import hf_hub_download as d; \
  d('stabilityai/SAME-S','model_config.json'); d('stabilityai/SAME-S','model.safetensors')"

# Seeded forward pass and per-stage dump.
python engine/ml/scripts/dump_same_references.py \
  --sa3-src /tmp/sa3-src \
  --config  <hf-cache>/model_config.json \
  --weights <hf-cache>/model.safetensors \
  --seed 1234 --samples 24576
```

`--out` defaults to the git-ignored build directory
`engine/ml/target/test-classes/same-s-references`, one of the locations the parity test
searches. Never write the dumps to a tracked path such as `src/test/resources`: they are
regenerable and must not be committed. The model load dominates the cost of a rerun (a few
seconds), so regenerating many times is cheap once the environment and cache exist.

## Stable Audio 3 Medium parity fixtures

`StableAudio3MediumParityTest` compares the medium transformer and SAME-L against outputs of the
published implementation. It skips, naming what is missing, until four directories exist. None is
bundled; produce them on a host with access to the gated `stabilityai/stable-audio-3-medium`
release (and, for the transformer dump, a CUDA GPU: the reference source runs the medium model's
attention through Flash Attention 2). With the environment and source clone of the previous
section, plus `transformers` and `sentencepiece` for the conditioner:

```bash
python -c "from huggingface_hub import hf_hub_download as d; \
  d('stabilityai/stable-audio-3-medium','model_config.json'); \
  d('stabilityai/stable-audio-3-medium','model.safetensors')"

# Weights (the Java model checks their shapes against its weight manifest when it loads them):
python engine/ml/scripts/extract_sa3_weights.py <hf-cache>/model.safetensors /data/sa3-medium-dit \
  --target dit
python engine/ml/scripts/extract_sa3_weights.py <hf-cache>/model.safetensors /data/same-l \
  --target ae

# Transformer reference: one forward pass on a seeded latent of 64 frames
# (writes engine/ml/target/test-classes/sa3-medium-dit-references):
python engine/ml/scripts/dump_sa3_dit_reference.py --variant medium \
  --sa3-src /tmp/sa3-src --checkpoint <hf-cache>/model.safetensors \
  --config <hf-cache>/model_config.json --t5-dir /path/to/t5gemma-b-b-ul2

# SAME-L reference: an encode and decode of 24576 seeded samples
# (writes engine/ml/target/test-classes/same-l-references). The SAME-L model_config.json
# comes from its standalone release; the weights may be the medium checkpoint's:
python engine/ml/scripts/dump_same_references.py --variant large \
  --sa3-src /tmp/sa3-src --config /path/to/SAME-L/model_config.json \
  --weights <hf-cache>/model.safetensors --weights-prefix pretransform.model. \
  --seed 1234 --samples 24576
```

Then run the test with `AR_SA3_MEDIUM_DIT_WEIGHTS=/data/sa3-medium-dit` and
`AR_SAME_L_WEIGHTS=/data/same-l` (the reference directories are found in `target/test-classes`,
or name them with `AR_SA3_MEDIUM_DIT_REFERENCES` and `AR_SAME_L_REFERENCES`), and
`AR_HARDWARE_MEMORY_SCALE=8`. The `--variant large` dump fails, rather than warns, when the
weights and the model disagree on any tensor, so a wrong `--weights-prefix` cannot produce a
silently meaningless fixture.

## CLAP2 audio-text weights and reference dumps

`extract_clap2_weights.py` converts a LAION CLAP2 checkpoint (`open_clip_model.safetensors`
from any of `laion/clap2-{xxs,xs,small,medium,large}-audioxl-s1B`) to the StateDictionary
`org.almostrealism.ml.clap.Clap2` loads. Besides renaming, it permutes the query/key rows of every
qkv projection from CLAP2's interleaved rotary pairing to the framework's split-half pairing,
swaps the halves of the audio feed-forward's gated projection, and appends the register token to
the patch embedding as one more input column (the module docstring explains each).
`test_extract_clap2_weights.py` covers the remap with synthetic tensors.

`dump_clap2_reference.py reference` loads a checkpoint through OpenCLIP and writes, under
`--out`, both the native weights and a reference dump of a musical probe set: NSynth one-shots
(two per instrument family, from a local copy of the NSynth test split, CC BY 4.0), synthesized
drum one-shots and a drum loop, and loops and stems sequenced from NSynth notes, each with its
32 kHz waveform and reference audio embedding, plus the token ids and reference text embeddings of
twenty tag captions and a `manifest.json` naming the tags that describe each clip.
`score_clap2_reference.py` reports the reference model's own tagging accuracy on a dump.

```bash
python3 -m venv /tmp/clap-venv
/tmp/clap-venv/bin/pip install open_clip_torch soundfile safetensors numpy tiktoken pyarrow protobuf
/tmp/clap-venv/bin/python engine/ml/scripts/dump_clap2_reference.py reference laion/clap2-xxs-audioxl-s1B \
    --nsynth /data/nsynth/test-00000-of-00001.parquet --out /data/clap2-xxs
/tmp/clap-venv/bin/python engine/ml/scripts/score_clap2_reference.py /data/clap2-xxs/references
```

`Clap2TaggingSpikeTest` reads the two directories through `AR_CLAP2_WEIGHTS` and
`AR_CLAP2_REFERENCES` (system property or environment variable), and the SAME-S weights for its
device-memory measurement through `AR_SAME_WEIGHTS`. Write the dumps outside the repository: they
hold audio and weights and must not be committed.

### CLAP2 caption tokenizer

`export_clap2_tokenizer.py export` validates the `r50k_base` tiktoken rank file a CLAP2 checkpoint
ships beside its weights (`open_clip_tiktoken/r50k_base.tiktoken`, named by the checkpoint's
`open_clip_config.json`) and copies it to the given path. The native
`org.almostrealism.ml.clap.Clap2Tokenizer` reads that file as it is (base64 token bytes and a rank
per line), so there is no conversion to another format; the validation checks the ranks are dense
and unique, every byte is a token, and the vocabulary ends below the text tower's control tokens.
`probe` writes the reference token ids of a set of captions (through OpenCLIP's own
`TikTokenTokenizer` over the same files) with the smallest rank file that encodes them exactly;
that pair is the committed resource under `engine/ml/src/test/resources/clap2/` that
`Clap2TaggingTest` checks tokenizer parity against in CI. `test_export_clap2_tokenizer.py` covers
the script with synthetic rank files.

```bash
python3 engine/ml/scripts/export_clap2_tokenizer.py export /path/to/hf/snapshot /data/clap2-small/r50k_base.tiktoken
/tmp/clap-venv/bin/python engine/ml/scripts/export_clap2_tokenizer.py probe /path/to/hf/snapshot \
    engine/ml/src/test/resources/clap2
```

`Clap2NativeTaggingTest` scores the probe set entirely natively, with the weights and dump above
and the exported rank file through `AR_CLAP2_TOKENIZER`.

## Workflow for Comparison Tests

1. **Extract weights and generate high-level references:**
   ```bash
   python extract_stable_audio_autoencoder.py /path/to/stable-audio.ckpt ../test_data/stable_audio
   ```

2. **Generate block-level references (optional, for debugging):**
   ```bash
   python generate_block1_from_pb.py
   python generate_residual_block_references.py
   ```

3. **Run Java comparison tests:**
   ```bash
   # Uses MCP test runner - see ml/CLAUDE.md for details
   ```
