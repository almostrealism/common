# RAVE: realtime audio variational autoencoder

This document describes the replication of RAVE (Caillon and Esling, "RAVE: A variational
autoencoder for fast and high-quality neural audio synthesis", arXiv:2111.05011, 2021) on this
framework: the architecture as published, the configuration targeted, the layers it needs and
where they live, how checkpoints map onto the implementation, how parity is checked, and the
stages of the work.

The implementation is in `org.almostrealism.ml.rave` (`engine/ml`): `Rave` is the entry point,
`RaveConfig` the configuration and checkpoint key mapping, `RaveEncoder` and `RaveDecoder` the two
halves, and the PDSL asset `/pdsl/audio/rave.pdsl` describes every unit they are chained from.

## Sources and licences

| Material | Where | Licence | What it permits here |
|----------|-------|---------|----------------------|
| Paper | arXiv:2111.05011 | arXiv distribution licence | Reading and implementing the described method. |
| Reference implementation | the `acids-ircam/RAVE` repository | Creative Commons Attribution-NonCommercial 4.0 International (CC BY-NC 4.0), per its `LICENSE` file | Reading it to establish facts needed for interoperability (module names, buffer layouts, padding conventions). Its code is not reproduced in this repository; copying or adapting it would bring CC BY-NC terms, which do not permit commercial use, into an Apache-licensed codebase. |
| Cached (streaming) convolutions | the `acids-ircam/cached_conv` repository | CC BY-NC 4.0, per its `LICENSE` file | The same as the reference implementation. |
| Pretrained models | linked from the reference implementation's README ("Pretrained models") | Stated per model on the download page; that page could not be reached from the host that wrote this stage, so the licence of each model must be read there before use. | No weights are distributed with this repository. The parity fixture is produced by the owner, locally, from weights obtained under their own terms, and is never committed. Treat a model as non-commercial unless its page states otherwise. |

The Java implementation, the PDSL asset and the fixture script were written from the paper and
from the architecture as described below. Where a convention could only be established from the
reference implementation (the exact name of every parameter, the layout of the filter bank buffer,
the sign convention of the multiband decomposition), the fact is recorded here in prose.

## The architecture as published

RAVE encodes audio into a low-rate latent and decodes it back, fast enough for realtime use. The
first published configuration (`v1` in the reference implementation) is:

**Multiband decomposition.** A pseudo-quadrature-mirror filter bank (PQMF) splits mono audio into
16 bands at 1/16 of the sample rate. It is a cosine-modulated bank: every band filter is a cosine
modulation of one Kaiser-window lowpass prototype whose cutoff is chosen (Lin and Vaidyanathan,
1998) so that the bank cancels its aliasing and reconstructs nearly perfectly. The attenuation is
100 dB. The checkpoint stores the bank as a `[16, K]` buffer `pqmf.hk`, `K` a power of two. Analysis
is a strided convolution with the bank (padding `K / 2`); synthesis is its transpose, scaled by 16,
computed in polyphase form. Odd bands are negated at even frames on both sides.

**Encoder.** A kernel-7 convolution maps the 16 bands to 64 channels. Four stages follow, one per
ratio `4, 4, 4, 2`: batch normalization, leaky ReLU (slope 0.2) and a strided convolution of kernel
`2r + 1` that divides the length by `r` and doubles the channels (64 to 1024). A last leaky ReLU and
a kernel-5 convolution in two groups give 256 channels: the mean and the scale of a diagonal
Gaussian posterior over 128 latent channels, at 1/2048 of the sample rate. The encoder's
convolutions have no bias and no weight normalization.

**Latent regularisation.** The posterior's standard deviation is `softplus(scale) + 1e-4`. During
training a latent is sampled with the reparametrization trick and the posterior is pulled towards a
standard normal by a KL divergence term weighted by `beta` (0.1 for `v1`). At inference the mean is
the latent.

**Decoder.** A kernel-7 convolution maps the 128 latent channels to 1024. Four stages follow, one
per ratio in reverse (`2, 4, 4, 4`): a leaky ReLU and a transposed convolution of kernel `2r`, stride
`r` and padding `r / 2` that multiplies the length by `r` and halves the channels, then a residual
stack of three residual layers, each a leaky ReLU, a kernel-3 convolution dilated by 1, 3 or 5, a
leaky ReLU and a kernel-3 convolution, added to its input. Every decoder convolution is
weight-normalized and has no bias. Three branches then form the 16 bands:

- **waveform**: a kernel-7 convolution to 16 channels, then `tanh`;
- **loudness**: a kernel-3 convolution to one channel, then `2 * sigmoid(x)^2.3 + 1e-7` (the
  exponentiated sigmoid of DDSP), which multiplies every band of the waveform;
- **noise**: three strided kernel-3 convolutions (ratios 4, 4, 4, leaky ReLU between them, no
  bias) predict, every 64 band-rate samples, 5 filter magnitudes per band, passed through the same
  exponentiated sigmoid after an offset of -5. Each frame's magnitudes become a Hann-windowed
  zero-phase impulse response of 64 samples, which filters 64 samples of uniform noise in
  `[-1, 1)`; the filtered frames are laid end to end and added to the bands.

The multiband synthesis turns the bands back into audio.

**Training** (not part of this stage) has two phases: a representation phase with a multiscale
spectral distance and the KL term, then an adversarial phase in which the encoder is frozen and the
decoder is fine-tuned against a multiscale discriminator with feature matching. The noise branch is
added to the output only once the model is warmed up (a `warmed_up` buffer); a published model is.

## Targeted configuration and why

This stage targets `v1` (`RaveConfig.v1()`): 44.1 kHz mono, 16 bands, capacity 64, 128 latent
channels, ratios `4, 4, 4, 2`, residual dilations `1, 3, 5`, noise ratios `4, 4, 4` with 5 bins.

- It is the architecture of the paper, and the only configuration whose decoder has all three
  published branches (waveform, loudness and noise).
- Every one of its convolutions pads symmetrically, which the framework's convolutions support.
- Its components are a strict subset of the later configurations' needs, so every layer built for
  it is reused by them.

The later `v2` configuration, used by many recently published models, differs: its encoder is made
of dilated residual units and strided convolutions of kernel `2r` (asymmetric padding), its decoder
has no loudness branch and instead splits its output into a waveform and a sigmoid amplitude, the
noise branch is optional, and Snake activations may replace the leaky ReLUs. It is a later stage.

## Layers and where they live

| Layer | Used for | Status | Where |
|-------|----------|--------|-------|
| 1D convolution | every convolution | existed | `ConvolutionLayerFeatures.convolution1d`, PDSL `conv1d` |
| Dilated 1D convolution | decoder residual layers | **added** | `ConvolutionLayerFeatures.convolution1d(..., dilation, groups, ...)`, PDSL `conv1d(w, stride, padding, dilation)` |
| Grouped 1D convolution | encoder output | **added** | same method, PDSL `conv1d(w, stride, padding, dilation, groups)` |
| Transposed 1D convolution | decoder upsampling | existed | `convTranspose1d`, PDSL `conv_transpose1d` |
| Weight normalization | decoder convolutions | existed (bind time) | `weightNormWeights`, applied by `RaveCodec.convolution` |
| Leaky ReLU | everywhere | **added** | `ActivationFeatures.leakyRelu`, PDSL `leaky_relu` |
| Inference batch normalization | encoder stages | **added** | `NormalizationLayerFeatures.batchNorm`, PDSL `batch_norm` |
| Exponentiated sigmoid | loudness and noise magnitudes | **added** | `ActivationFeatures.expSigmoid`, PDSL `exp_sigmoid` |
| Softplus | posterior standard deviation | **added** | `ActivationFeatures.softplus` |
| Residual connection, element-wise product, sum of branches | residual layers, waveform times loudness, plus noise | existed | PDSL `accum`, `product`, `accum_blocks` |
| Pseudo-QMF bank design (Kaiser prototype, cutoff search) | synthetic tests | **added** | `SignalLayerFeatures.pseudoQmfBank` |
| Multiband analysis and synthesis | input and output | **added** | `SignalLayerFeatures.multibandAnalysis` / `multibandSynthesis`, PDSL `multiband_analysis` / `multiband_synthesis` |
| Zero-phase impulse response from bin magnitudes | noise branch | **added** | `SignalLayerFeatures.zeroPhaseImpulseResponseBasis` (a dense weight) |
| Frame-wise convolution | noise branch | **added** | `SignalLayerFeatures.frameConvolution`, PDSL `frame_convolve` |
| Uniform noise | noise branch | existed | `rand`, wrapped by `Rave.uniformNoise` |
| Cached (streaming) convolution | realtime streaming | missing | a later stage |

Every added layer is a general framework layer with its own tests
(`DilatedGroupedConvolutionTest`, `LeakyReluExpSigmoidBatchNormTest`, `SignalLayerFeaturesTest` in
`engine/utils`). The loudness convolution's single output channel is bound repeated once per band,
so its envelope multiplies every band element-wise; the noise offset of -5 is bound as the bias of
the last noise convolution. Both are exact.

## Checkpoint key mapping

`RaveConfig.checkpointShapes(bankTaps)` lists every parameter of a published checkpoint with its
shape. For `v1` (88 parameters):

| Published name | Shape | Unit of `rave.pdsl` |
|----------------|-------|---------------------|
| `pqmf.hk` | `[16, K]` | `rave_multiband_analysis`, `rave_multiband_synthesis` |
| `encoder.encoder.net.0.weight` | `[64, 16, 7]` | `rave_projection` |
| `encoder.encoder.net.<1 + 3i>.{weight, bias, running_mean, running_var}` | `[64 * 2^i]` | `rave_encoder_stage` |
| `encoder.encoder.net.<3 + 3i>.weight` | `[64 * 2^(i+1), 64 * 2^i, 2 r_i + 1]` | `rave_encoder_stage` |
| `encoder.encoder.net.14.weight` | `[256, 512, 5]` | `rave_encoder_output` |
| `decoder.net.0.weight_{g, v}` | `[1024, 128, 7]` | `rave_projection` |
| `decoder.net.<1 + 2s>.net.1.weight_{g, v}` | `[in, in / 2, 2r]` | `rave_upsample` |
| `decoder.net.<2 + 2s>.net.branches.0.net.<l>.net.aligned.branches.0.<1, 3>.weight_{g, v}` | `[out, out, 3]` | `rave_residual_layer` |
| `decoder.synth.branches.0.weight_{g, v}` | `[16, 64, 7]` | `rave_synthesis` (waveform) |
| `decoder.synth.branches.1.weight_{g, v}` | `[1, 64, 3]` | `rave_synthesis` (loudness) |
| `decoder.synth.branches.2.net.<0, 2, 4>.weight` | `[64, 64, 3]`, `[64, 64, 3]`, `[80, 64, 3]` | `rave_noise_stage`, `rave_noise_synthesis` |

A training checkpoint stores each weight-normalized convolution as `weight_g` and `weight_v`; an
exported model stores the folded `weight`. Both are accepted. Buffers that carry no parameter
(`pqmf.h`, the bank's derived convolutions, `num_batches_tracked`, `warmed_up`, `target_size`,
streaming caches, latent projections) are ignored. `RaveCheckpointMappingTest` checks the names and
shapes against an independent listing, builds both forms and checks they decode identically.

## Tests

| Test | What it proves |
|------|----------------|
| `RaveSyntheticTest` | On small synthetic weights: the shape after every unit of the encoder and decoder, reconstruction by the multiband decomposition alone (16 bands, 100 dB), determinism of both halves, that the noise branch reaches the output and vanishes with zero noise, and the posterior read from the encoder. |
| `RaveCheckpointMappingTest` | The key mapping, as above. |
| `RaveParityTest` | Every stage against the reference implementation on a fixture; skipped with a message when no fixture is present. |
| `RaveMeasurementTest` | Compile time, kernel count and peak device memory of the target configuration on one second of audio (synthetic weights). |

## Producing the parity fixture

On a host with the published weights, Python and network access:

1. Install the reference implementation and the protobuf bindings:
   `pip install acids-rave numpy protobuf`, then run `engine/ml/scripts/generate_protobuf_python.sh`
   if `collections_pb2.py` is missing.
2. Obtain a `v1` model. A published model is an exported TorchScript file; turn it back into a run
   with the reference implementation's own command: `rave uncompile --model model.ts --out run/`.
   The script checks that the run is the `v1` architecture and stops otherwise.
3. Run `python engine/ml/scripts/dump_rave_references.py --run run/`. It writes the weights and the
   references to `engine/ml/target/test-classes/rave-v1-references`, which the parity test
   searches. Elsewhere, pass `--out` and point the test at it with `-DAR_RAVE_FIXTURE=<dir>` or the
   `AR_RAVE_FIXTURE` environment variable.
4. Run `RaveParityTest`. Never commit the fixture.

The script runs the reference model without streaming caches and records the noise its decoder
draws, so the Java decoder is given exactly the same noise.

## Measurements

`RaveMeasurementTest` builds the `v1` encoder and decoder on synthetic weights for 45056 samples
(22 latent frames, the smallest whole number of frames covering one second at 44.1 kHz), and
records cold compile time, kernel count and peak tracked device memory. Recorded when this stage
was written, on the Metal backend of an Apple silicon host (each half compiled cold, then run once):

| Half | Compile | Build, compile and run | Kernels | Peak tracked device memory | Peak process footprint |
|------|---------|------------------------|---------|----------------------------|------------------------|
| Encoder, `[1, 1, 45056]` to `[1, 256, 22]` | 1.4 s | 2.5 s | 51 | 411 MB | 1.79 GB |
| Decoder, `[1, 128, 22]` to `[1, 1, 45056]` | 2.0 s | 5.7 s | 125 | 480 MB | 1.85 GB |

Tracked device memory includes the weights, which the synthetic dictionary and the folded
weight-normalized copies both hold. These numbers are for offline inference of a one-second clip;
realtime streaming (stage 3) processes small blocks and is measured separately when it exists.

## Stages

1. **Architecture on synthetic weights** (this stage): the missing layers as general framework
   layers, the `v1` encoder and decoder for offline inference, the checkpoint key mapping, the
   parity test and its fixture script.
2. **Parity with published weights**: the owner produces the fixture; any disagreement is traced
   stage by stage (`rave_bands`, `rave_encoded`, `rave_decoded`) and fixed.
3. **Streaming**: cached convolutions (each convolution keeps the tail of its previous input as
   padding), the delay compensation between branches, and block-by-block processing at a fixed
   buffer size, so the model runs in an audio callback; checked against the reference's streaming
   mode.
4. **The `v2` configuration**: dilated residual encoder units, kernel-`2r` strided convolutions
   with asymmetric padding, amplitude-modulated output, optional Snake activations.
5. **Training**: multiscale spectral distance, KL regularisation with warm-up, the adversarial
   phase with its discriminators, owned by `ModelOptimizer`.

## Framework gaps found

- A deeply nested producer graph can overflow the expansion-width estimate of
  `ParallelProcessContext.accumulateExpansionWidth` (`Math.multiplyExact`) during
  `Process.optimize`, which then fails with `ArithmeticException: long overflow` instead of
  isolating. It was hit by a 32-level Horner evaluation of the Kaiser window's Bessel function; the
  series is now written as a flat sum, so nothing here depends on it.
- The multiband synthesis first interleaved its polyphase components with `permute(0, 2, 1)`
  followed by a reshape; inside the full synthesis chain that produced mostly zeros on the Metal
  backend, while the same permute after a convolution alone was correct. The interleave is now an
  index gather (`SignalLayerFeatures.interleave`); the root cause of the permute behaviour was not
  isolated.
- No streaming (cached) convolution exists yet (stage 3).
- `convolution1d` pads symmetrically only; `v2` needs asymmetric padding (stage 4).
