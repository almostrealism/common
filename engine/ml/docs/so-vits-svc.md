# so-vits-svc replication

A native replication of the so-vits-svc singing voice conversion synthesizer on the
framework: content features from a pretrained speech encoder, a pitch track and a speaker
identity in, a waveform out. The code is in `org.almostrealism.ml.sovits`
(`SoVitsConfig`, `SoVitsModel`); the general layers it is built from are in
`domain/graph`, `compute/time` and `engine/ml` and are listed below.

This document describes the first stage. It is implemented from the published architecture
description, configuration and code behaviour; no reference source is copied into this
repository.

## Version targeted, and why

**so-vits-svc 4.1, branch `4.1-Stable` of `svc-develop-team/so-vits-svc`, at its default
configuration template (`configs_template/config_template.json`).**

- 4.1-Stable is the last stable branch the project published; its README announces that
  the repository is entering an archived state, so the architecture is not moving.
- 4.0 differs from 4.1 in the speech-encoder features it consumes (256-channel ninth-layer
  ContentVec features, `vec256l9`, against 768-channel twelfth-layer features, `vec768l12`)
  and in a padding formula of the decoder that gives the same result at the default rates.
  4.1 reads 4.0 configurations through `speech_encoder: vec256l9`, so a 4.0 model is a
  configuration of this replication (`contentChannels = 256`), not a separate one.
- Optional 4.1 features that the default template switches off are out of scope for this
  stage and named below: the volume embedding, the transformer flow, depthwise
  convolutions, shared flow parameters, the snake-activation decoder, and the speaker
  encoder. Automatic pitch prediction is built by the default template but used only when
  inference asks for it; inference here takes pitch as an input.

## Parts as published, and their status here

| Part | As published (4.1 default) | Status |
|---|---|---|
| Speech content encoder | A pretrained self-supervised speech model run outside the synthesizer: ContentVec, twelfth transformer layer, 768 channels at the 16 kHz model's frame rate, interpolated to one frame per 512 output samples. Alternatives selectable by configuration (HuBERT-soft, Whisper PPG, WavLM, DPHuBERT, Chinese HuBERT). | **Not replicated.** The synthesizer consumes the features as an input. A ContentVec/HuBERT encoder is a separate replication (a later stage). |
| Pitch extraction | An external estimator (Parselmouth, DIO, Harvest, CREPE, RMVPE or FCPE, selected at inference) producing f0 in Hz per frame and an unvoiced flag. | **Not replicated.** Pitch and voicing are inputs. |
| Pitch embedding | f0 mapped to 256 coarse bins on the mel scale `1127 ln(1 + f/700)` between 50 Hz and 1100 Hz, rounded and clamped to [1, 255]; a 256 × 192 embedding table. | **Done**: `SoVitsModel.coarsePitch` on device, table lookup by `rows`. |
| Voicing embedding | A 2 × 192 table indexed by the unvoiced flag. | **Done.** |
| Content projection | `Conv1d(768 → 192, k = 5, p = 2)`. | **Done.** |
| Speaker embedding | A 200 × 768 table (`emb_g`) indexed by speaker id; speaker mixing weights the rows. | **Done**: weighted rows, so one-hot ids and mixes are the same path. |
| Prior encoder (`enc_p`) | Six post-norm layers of two-head self-attention with windowed relative positions (window 4, embeddings shared by heads) and a ReLU convolutional feed-forward (k = 3, 768 channels), channel LayerNorm (eps 1e-5); a pointwise projection to mean and log-scale of the 192-channel latent. Sampling `z = m + ε · exp(logs) · 0.35`. | **Done**: new general layer `RelativePositionAttentionFeatures`. |
| Posterior encoder (`enc_q`) | A 16-layer WaveNet-style gated stack over the linear spectrogram (1025 bins), used only in training. | **Not needed for inference.** Its layers are the same general gated stack as the flow's; training is a later stage. |
| Normalising flow | Four mean-only affine couplings, each followed by a channel flip; the coupling network is pointwise in, a four-layer speaker-conditioned gated residual stack (k = 5, dilation rate 1, weight-normalised), pointwise out. Inference runs it in reverse. | **Done**: new general layers `CouplingFlowFeatures` and `ResidualConvolutionFeatures.gatedResidualStack`; invertibility shown numerically. |
| Decoder (NSF-HiFi-GAN) | Weight-normalised `Conv1d(192 → 512, k = 7)` plus a speaker projection; five stages of leaky ReLU (0.1), weight-normalised transposed convolution (rates 8, 8, 2, 2, 2; kernels 16, 16, 4, 4, 4), the excitation brought to the stage's rate by a strided convolution, and the mean of three multi-receptive-field residual blocks (kernels 3, 7, 11; dilations 1, 3, 5); leaky ReLU (0.01), weight-normalised `Conv1d(16 → 1, k = 7)`, tanh. | **Done**: producer-level transposed convolution, dilated convolution and `dilatedResidualBlock`. |
| Source-filter excitation | A harmonic-plus-noise source: f0 held per frame, harmonics 1–9, per-sample phase increment `(k f0 / 44100) mod 1` accumulated with a random initial phase for each overtone, sines of amplitude 0.1 where voiced, Gaussian noise of deviation 0.003 voiced and 0.1/3 unvoiced; merged by `Linear(9 → 1)` and tanh. | **Done**: new general layer `HarmonicSourceFeatures` (phase as a frame-level cumulative sum, no per-sample loop). |
| Optional pitch predictor (`f0_decoder`) | A small transformer predicting log-f0 from content and speaker. | **Not replicated** (off at inference by default). |
| Feature retrieval / clustering, shallow diffusion, enhancer | Inference-time options that post-process content features or the output with additional models. | **Out of scope**; later stages if wanted. |

## General layers added

All are model-agnostic, carry no so-vits-specific names, and have their own tests. Other
replications needing weight-normalised and transposed convolutions, residual dilated stacks
or a neural vocoder generator should use them.

| Layer | Location | Tests |
|---|---|---|
| Dilated 1D convolution, producer and block forms (`convolution1d(..., dilation)`) | `ConvolutionLayerFeatures` | `DilatedConvolutionTests` |
| Producer-level transposed 1D convolution (`convTranspose1d(Producer, ...)`, the existing block now delegates to it) | `ConvolutionLayerFeatures` | `ConvTranspose1dReferenceTest`, existing |
| Convolution parameters read from a weight group, plain or weight-normalised (the `ConvolutionWeights(WeightGroup, String)` constructor), or given as a magnitude and direction (`ConvolutionWeights.weightNormalized`); `setup()` computes the filters of a weight-normalised one, which the object owns and releases | `ConvolutionWeights` | `SoVitsModelTest` (published names) |
| Length-preserving convolution, WaveNet-style gated residual stack with global or local conditioning, HiFi-GAN-style dilated residual block | `ResidualConvolutionFeatures` | `ResidualConvolutionTests` |
| Affine coupling (mean-only or scaling) and its inverse; channel flip | `CouplingFlowFeatures` | `CouplingFlowTests` (round trips to < 1e-5) |
| Reverse along an axis | `SlicingFeatures.reverse` | `DilatedConvolutionTests.reverseHandChecked` |
| Leaky ReLU (producer and layer), gated tanh | `ArithmeticFeatures`, `ActivationFeatures` | `DilatedConvolutionTests` |
| Group/layer normalisation as a producer (`normalize`), channel layer norm over `[B, C, L]` | `NormalizationLayerFeatures` | `NormTests` |
| Harmonic oscillator bank and neural source-filter excitation | `HarmonicSourceFeatures` (`compute/time`) | `HarmonicSourceTests` |
| Windowed relative-position multi-head self-attention and its post-norm encoder layer | `RelativePositionAttentionFeatures` (`engine/ml`) | `RelativePositionAttentionTest` |

## Checkpoint key mapping

`SoVitsConfig.weightShapes()` lists the published name and shape of every parameter the
inference path reads, in the published checkpoint layout (the `model` dictionary of a
`G_*.pth` file). Weight-normalised convolutions appear as their stored `weight_g` and
`weight_v`, and their filters are computed when the model's setup runs, which compiling it does.
`SoVitsModelTest.inferenceReadsExactlyThePublishedNames`
checks that building the graph reads exactly those names and none of the training-only
posterior encoder's; `publishedLayout` checks the published configuration's shapes against
the architecture. The flow's couplings sit at the even indices of `flow.flows` (the odd
indices are the parameterless flips).

Checkpoints are PyTorch pickles. They are converted to the framework's protobuf state
dictionary with the existing extraction tooling (`engine/ml/scripts/safetensors_extractor.py`,
`write_state_dictionary`); loading a `.pth` directly is not supported. Checkpoints saved with
PyTorch's newer parametrised weight norm name the parameters
`parametrizations.weight.original0/1` instead of `weight_g/weight_v`; 4.1 uses the older form,
and a converter for the newer form is a one-line rename rule when needed.

## Inference path on synthetic weights

`SoVitsModelTest` assembles the whole path on small seeded weights with every
structural feature of the published configuration and checks:

- the shape at every stage (`stageShapes`);
- that changing the content of one frame, the pitch of one frame, the voicing of one frame,
  or the speaker each changes the waveform, and that the seed of the random inputs both
  determines the output and changes it (`conditioningReachesOutputAndSeedDetermines`);
- the coarse pitch bins by hand (`coarsePitchHandChecked`);
- that the compiled model's first forward pass equals the stage methods evaluated one after
  another (`compiledMatchesStages`).

`SoVitsModel` is a `Model` whose main input is the content and whose auxiliary inputs are, in
`forward` order, the excitation noise, the pitch, the voicing, the speaker weights, the prior
noise and the overtone initial phases. The excitation input is first because it reads the
captured pitch and phases, and a compiled model runs its auxiliary inputs in reverse order of
addition (now stated on `Model.addInput`); in the other order the excitation read the previous
call's pitch. The random draws are inputs so that the
caller's seed determines the output and so that a reference's recorded noise can be fed in: the
framework's random streams are not PyTorch's, so the same seed does not reproduce the
reference's noise.

Each encoder layer, coupling and decoder stage is a separate layer of the model. Composing the
whole path into one expression does not work today: computation signatures are recomputed
recursively at construction without memoisation, so every reused intermediate (a residual read
twice, a signal read by three residual blocks, q/k/v projections of one signal) multiplies the
construction cost through the depth of the graph, and the composed path did not finish
constructing in 20 minutes. A tracker task covers that framework gap. The stage methods of
`SoVitsModel` are public, so tests and the parity check evaluate stages one at a time.

### Cost of one second of output

`SoVitsModelTest.oneSecondAtPublishedConfiguration` (a long test) builds the published
configuration on synthetic weights, 87 content frames (44 544 samples), and logs the compile
time, the number of compiled kernels and the peak growth of tracked device memory.

Measured on a 10-core CPU agent host with 11 GB of memory (OpenCL CPU backend), with
`-DAR_LONG_TESTS=enabled -XX:MaxDirectMemorySize=7g`:

| Quantity | Value |
|---|---|
| `compile()` (graph construction and optimisation) | 4.0 s |
| First forward pass, including compiling every kernel | 374 s |
| Compiled kernels | 284 (284 distinct operations) |
| Peak growth of tracked device memory, sampled after the forward pass | 758 MB |

The output had the right length and was finite. These are first numbers, not targets:

- Almost all of the first forward is kernel compilation. The time of a warm forward pass was
  not measured.
- With the JVM's default direct-memory limit (1 GB on this host) the forward pass failed
  while allocating intermediate results. The true peak is therefore above the sampled
  758 MB, and the test is marked `highMemory`, so the CI profile does not run it.
- Writing the operation profile to XML ran out of heap, so the test does not save it.

A tracker task covers the memory and first-pass cost.

## Parity against the reference

`SoVitsParityTest` compares, stage by stage (prior statistics, flow output, merged excitation,
decoder output, and end to end), against a fixture produced by the reference code. Without the
fixture it is skipped with a message naming what is missing; on a host that declares
`AR_SOVITS_REFERENCES` it fails instead.

The fixture needs **no pretrained weights and no voice data**:
`engine/ml/scripts/dump_sovits_references.py` builds the reference synthesizer at the published
default configuration, replaces every parameter with seeded normal values, runs inference on a
random content matrix and a synthetic pitch contour, and records the three random tensors the
reference draws alongside the inputs and each stage's output. Random weights test that the
replication computes the same function as the reference as well as trained weights would.

To produce it, on a host with Python and network access:

```bash
git clone -b 4.1-Stable https://github.com/svc-develop-team/so-vits-svc /path/to/so-vits-svc
pip install -r /path/to/so-vits-svc/requirements.txt protobuf
cd engine/ml/scripts && ./generate_protobuf_python.sh
python dump_sovits_references.py --sovits-src /path/to/so-vits-svc
# writes engine/ml/target/test-classes/sovits-references/{weights,references}
```

Then run `SoVitsParityTest` (or set `AR_SOVITS_REFERENCES` to another output directory). The
fixture is a few hundred MB of regenerable data and must not be committed. The tolerances in
the test are initial values; the first run logs the error of every stage for calibration.

The project publishes no demonstration weights to use instead (see licences), and the fixture
does not need any. Do not substitute a voice model of a real person.

## Licences

| Component | Licence | What it permits |
|---|---|---|
| so-vits-svc reference code (4.1-Stable) | AGPL-3.0, plus "Terms of Use" in the README | The code may be used, modified and redistributed, with modified versions offered over a network required to provide their source under the AGPL. The README's terms additionally state that the project is for academic purposes and not for production, require videos made with it to disclose their input sources, place responsibility for dataset authorisation and infringement on the user, prohibit illegal, religious and political use, deem continued use to be agreement, and ask other uses to contact the maintainers. Those terms are the project's own conditions on use of its code; nothing from the code is in this repository. |
| so-vits-svc pretrained models | none published | The README states that the project ships no models and that the base `G_0.pth`/`D_0.pth` are to be obtained "from svc-develop-team (TBD) or anywhere else". There are no official demonstration weights; third-party models carry whatever terms their authors set and frequently imitate real people. None are used here. |
| ContentVec (speech encoder) | code MIT | The weights (`checkpoint_best_legacy_500.pt`, distributed via a file-hosting link) carry **no separate licence statement** in the repository; the MIT licence text covers the repository. Whether it extends to the weights is not settled by the published sources. The README's smaller alternative is a copy of the HuBERT-base checkpoint hosted in a third-party repository whose licence was not verified. |
| HuBERT-soft (alternative encoder) | MIT (code and repository) | Permissive. |
| NSF-HiFi-GAN pretrained vocoder (openvpi, release `nsf-hifigan-v1`) | Weights CC BY-NC-SA 4.0; code AGPL-3.0 | **Non-commercial only**, with attribution and share-alike. It is used by so-vits-svc only for the optional enhancer and shallow diffusion, not by the synthesizer replicated here, whose decoder weights are part of each trained model. |
| RMVPE, FCPE, CREPE and the other pitch estimators | not verified | The RMVPE licence file could not be retrieved. Pitch extraction is outside this stage. |

## Details the published sources do not settle

- **Rounding of coarse pitch.** The reference uses PyTorch's round-half-to-even; this
  implementation rounds half up (`floor(x + 0.5)`). They differ only when the scaled mel value
  is exactly an odd half-integer.
- **Random streams.** The reference's noise comes from PyTorch's generator seeded per call
  (default seed 52468). Bit-identical noise cannot be produced by another generator, so parity
  uses recorded noise.
- **Phase accumulation precision.** The reference accumulates phase sample by sample in
  single precision with a wrap correction; this implementation accumulates per frame and
  wraps every term. The values agree to rounding; the long-sequence error of the reference's
  accumulation is not documented.
- **Sequence masks.** The published inference passes full-length masks of ones; padding masks
  for batched sequences of different lengths are not implemented.
- **Speaker mixing.** The reference mixes speakers by a time-varying mix in a separate code
  path; this implementation mixes by a constant weight vector, which covers the single-speaker
  and constant-mix cases only.
- **The automatic pitch predictor** is not described beyond its code and is not replicated.

## What was not done in this stage

- Measurements on a GPU backend; the figures above are from the CPU backend of the agent host.
- The structural part of the model is assembled in Java producer code rather than described in
  PDSL, because a PDSL layer cannot yet introduce a second model input (the speaker, pitch and
  noise inputs here); a tracker task covers that gap.

## Stages that follow

1. **Parity**: produce the fixture with the script, run `SoVitsParityTest`, calibrate the
   tolerances, and fix any discrepancy.
2. **Checkpoint conversion**: a `.pth` → protobuf converter rule set for real checkpoints
   (state dictionary under `model`), with the `parametrizations` rename.
3. **Content encoder**: replicate ContentVec/HuBERT feature extraction (a transformer over a
   convolutional waveform front end) with its own parity, after its weight licence is settled.
4. **Pitch**: a pitch estimator (RMVPE or a classical estimator) or documented use of an
   external one; the automatic pitch predictor.
5. **Compiled model and streaming**: a compiled multi-input model with argument-bound inputs,
   chunked inference for long inputs, and performance work on the decoder.
6. **Training path** (optional): the posterior encoder, discriminators and losses.
