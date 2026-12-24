# The RAVE audio autoencoder

RAVE is a convolutional variational autoencoder for audio that is small enough to run in real time.
It is described in A. Caillon and P. Esling, "RAVE: A variational autoencoder for fast and
high-quality neural audio synthesis" (arXiv 2111.05011). `RaveAutoEncoder` implements its encoder and
decoder for inference, with the weights of a published checkpoint.

| What | Where |
|------|-------|
| The model: weights, stage order, shape checks | `RaveAutoEncoder` |
| Sizes, and the checkpoint name of every weight | `RaveConfig` |
| The structure of each stage | `pdsl/audio/rave.pdsl`, `pdsl/audio/filter_bank.pdsl` |
| The filter bank | `CosineModulatedFilterBank` (`ar-time`) |
| Structure, key mapping, reconstruction, determinism | `RaveAutoEncoderTest` |
| Comparison with the reference model | `RaveAutoEncoderParityTest`, `engine/ml/scripts/dump_rave_references.py` |
| Compile time, kernels and memory | `RaveAutoEncoderProfileTest` |

## Status: what has and has not been verified

The structure is tested on synthetic weights. **It has not been compared with a published
checkpoint.** The layout of the checkpoint (its key names, the exact kernel sizes, the padding of each
convolution and the constants of the activations) was written from knowledge of the published model on
a host with no network access. Neither a checkpoint nor the reference repository was at hand to
confirm it. Treat every such detail below as a statement to be confirmed by the reference dump, not
as established.

The dump is designed to make an error visible. `RaveAutoEncoder` compares the name and shape of every
weight it is given with `RaveConfig`, the only statement of the layout, and
`dump_rave_references.py --list-only` prints what a checkpoint has. The parity test compares stage by
stage, so a wrong padding or constant shows up at the first stage that has it.

## Licence

To be confirmed by the owner against the current text of the reference repository and of the model
that is used, before any weights are downloaded or shipped:

- The reference code is understood to be published under Creative Commons
  Attribution-NonCommercial 4.0. That permits use, sharing and adaptation with attribution, for
  non-commercial purposes only.
- Pretrained models are distributed separately, and each has the terms its author gave it. They must
  not be assumed to be freer than the code.

No reference source is copied into this repository. The implementation follows the paper and the
architecture's description, and the interoperability facts it needs (tensor names and shapes) are
restated in `RaveConfig`. No weights, and no activations computed from them, are committed. The dump
script imports a copy of the reference that the person running it has installed. Weights obtained
under a non-commercial licence stay non-commercial when they are loaded here: the licence of this
framework does not change theirs.

## The variant implemented

The target is the model of the paper, usually called v1, for mono audio at 48 kHz
(`RaveConfig.published()`):

| Setting | Value |
|---------|-------|
| Sub-bands | 16 |
| Filter bank taps | 512, 32 for each sub-band sample |
| Encoder channels | 64, doubled by each stage to 1024 |
| Encoder strides | 4, 4, 4, 2 |
| Latent channels | 128 |
| Samples per latent frame | 2048 (about 43 ms) |
| Noise branch | 3 convolutions of stride 4; 5 frequencies in each sub-band |
| Padding | centered |

It was chosen because it is the configuration the paper specifies and evaluates, and because its
layers are the common base of the later variants. Those change parts of it: v2 changes the
activations, the residual units and the noise branch, other configurations quantize the latent, and
the causal configurations change only the padding. Starting from the later ones would have meant
implementing choices the paper does not describe.

## Architecture

```
encoder                                              decoder
[batch, 1, samples]                                  [batch, 128, frames]
filter bank, 16 sub-bands     [16, samples / 16]     convolution, kernel 7      [1024, frames]
convolution, kernel 7         [64, samples / 16]     4 stages, strides 2 4 4 4  [64, frames * 128]
4 stages, strides 4 4 4 2     [1024, frames]         waveform * loudness + noise [16, frames * 128]
convolution, kernel 5         [256, frames]          filter bank inverse        [1, frames * 2048]
mean                          [128, frames]
```

**Multiband decomposition.** The audio is split into 16 sub-bands, each at 1/16 of its rate, so that
the network works on sequences 16 times shorter. The bank is a pseudo quadrature mirror filter bank:
all of its filters are one low-pass prototype, modulated by cosines. Critical sampling reverses the
spectrum of every odd band; negating every other sample of those bands turns it the right way up, so
that neighbouring bands meet at like frequencies.

**Encoder.** Each stage is a batch normalization, a leaky ReLU of slope 0.2 and a strided convolution
whose kernel spans two strides and one sample, doubling the channels. The last convolution has two
groups, so the mean and the scale of the latent are computed from separate halves of the channels.

**Latent regularization.** In training the latent is sampled from a Gaussian with the encoder's mean
and scale, and the divergence from a standard normal is added to the loss with a small weight. For
inference `RaveAutoEncoder` returns the mean, so encoding is deterministic. After training, the
published method finds the principal components of the latent and keeps the number needed for a chosen
fidelity; that is not implemented yet.

**Decoder.** Each stage is a leaky ReLU, a transposed convolution that halves the channels, and three
residual units whose first convolution is dilated by 1, 3 and 9. Three branches read the result:

- *waveform*: a convolution to 16 sub-bands and a tanh;
- *loudness*: a convolution to one channel and an amplitude activation,
  `2 * sigmoid(x)^2.3 + 1e-7`, which scales every sub-band of the waveform alike;
- *noise*: three strided convolutions give the magnitude response of a filter, at 5 frequencies in
  each sub-band and once every 64 sub-band samples. Each response is turned into a zero-phase impulse
  response, which filters a frame of white noise.

The waveform times the loudness, plus the noise, are the sub-bands of the output.

The white noise is an argument of `RaveAutoEncoder.decoder`, not something the model draws. A caller
who refills the collection before each forward pass gets the published behaviour, and one who does
not gets a deterministic decoder, which is also what lets the noise branch be compared with the
reference sample by sample.

## The layers it needs

Everything the model needs is a general layer; none is specific to it.

| Layer | PDSL | Provided by | New |
|-------|------|-------------|-----|
| Filter bank design and polyphase weights | `filter_bank_analysis`, `filter_bank_synthesis` | `CosineModulatedFilterBank` | yes |
| Sub-band inversion | `subband_inversion` | `ConvolutionLayerFeatures.subbandInversion` | yes |
| Convolution with separate padding of each end, dilation and groups | `conv1d`, long form | `ConvolutionLayerFeatures.convolution1d` | yes |
| Filtering with a response for every frame | `convolve_frames` | `ConvolutionLayerFeatures.framewiseConvolution` | yes |
| Magnitude responses to impulse responses | weights of a grouped `conv1d` | `SpectralFeatures.zeroPhaseFilterBasis` | yes |
| Batch normalization with recorded statistics | `batch_norm` | `NormalizationLayerFeatures.batchNorm` | yes |
| Leaky ReLU, amplitude activation | `leaky_relu`, `exp_sigmoid` | `ActivationFeatures` | yes |
| Transposed convolution | `conv_transpose1d` | `ConvolutionLayerFeatures.convTranspose1d` | rewritten |
| Latent mean | | `VAEBottleneck` | latent size is now a parameter |
| Residual connections, branches, products, tanh | `accum`, `accum_blocks`, `product`, `tanh_act` | PDSL | no |
| Weight normalization | | `ConvolutionLayerFeatures.weightNorm`, run by the setup of each stage | split from `weightNormWeights` |

The filter bank folds the signal into 16 channels first, which makes analysis and synthesis ordinary
16-to-16 channel convolutions with a kernel of 32 rather than 512-tap filters over a zero-stuffed
signal. The transposed convolution sums only the kernel elements that meet an input sample. It
previously placed zeros between the input samples and summed over the whole kernel; on this model the
change took each of the larger upsampling kernels from about 180 ms to 20 ms, and the decoder from
1.33 s to 0.50 s for one second of audio.

## Weights

`RaveConfig.getLayers()` pairs each layer's role in the asset with its name in the checkpoint, and
`RaveConfig.weightShapes()` lists every tensor that is read:

| Checkpoint name | Role in the asset |
|-----------------|-------------------|
| `pqmf.hk` | the filters of the filter bank, `[16, 512]` |
| `encoder.net.0` | `encoder.input` |
| `encoder.net.{3i + 1}`, `encoder.net.{3i + 3}` | `encoder.stage{i}.norm`, `encoder.stage{i}.down` |
| `encoder.net.14` | `encoder.output` |
| `decoder.net.0` | `decoder.input` |
| `decoder.net.{2i + 1}.net.1` | `decoder.stage{i}.up` |
| `decoder.net.{2i + 2}.net.{u}.aligned.branches.0.{1, 3}` | `decoder.stage{i}.unit{u}.dilated`, `.plain` |
| `decoder.synth.branches.0`, `.1` | `synthesis.waveform`, `synthesis.loudness` |
| `decoder.synth.branches.2.net.{0, 2, 4}` | `synthesis.noise.conv{0, 1, 2}` |

The decoder's convolutions outside the noise branch are weight-normalized. They may be stored as
`weight_g` and `weight_v`, or already combined as `weight`. A missing tensor, or one of another shape,
is an error that names it. The filter bank uses the filters in the checkpoint, not the closed-form
design, because the network was trained on the sub-bands of the former.

## Measurements

One second of audio at 48 kHz, padded to 24 latent frames (49152 samples, 1.024 s), with the published
configuration and synthetic weights. Measured by `RaveAutoEncoderProfileTest` on a 20-core ARM host
with no GPU, on the native CPU backend in double precision:

| | Encoder | Decoder |
|---|---|---|
| Compile time, including the weights derived from the checkpoint | 0.98 s | 3.62 s |
| Kernels compiled, including those of the first forward pass | 40 | 125 |
| First forward pass, which compiles most of them | 1.87 s | 8.35 s |
| Later forward passes | 0.12 s | 0.41 s |
| Peak memory held by the framework | 327 MB | 363 MB |

The framework held 316 MB before the encoder was compiled, nearly all of it weights, which leaves
12 MB of working memory for the encoder and 47 MB for the decoder. In single precision these are half
as large. The peak resident size of the whole process was 1159 MB. **GPU figures are missing**: no GPU
was available, so the peak device memory here is that of the CPU backend, where device memory is host
memory.

Every convolution other than the transposed ones is computed by one program, a `weightedSum`, whatever
its padding, dilation and groups. A training step of a 32-channel convolution over 128 samples takes
0.04 s, and 0.05 s with a dilation of 3. The transposed convolution is a
`LoopedWeightedSumComputation`, whose gradient is computed through the whole Jacobian of the output:
a convolution of that size computed by it took 1.46 s for one step. It needs a reduced derivative
before this model can be trained.

The multiband decomposition alone reconstructs its input with an error 74 dB below the signal with
the closed-form bank (`RaveAutoEncoderTest.filterBankStagesReconstruct`), measured away from the ends.

## Limitations

- Parity with a published checkpoint is not established (see Status).
- The filter bank does not reconstruct the first and last few hundred samples accurately, because its
  filters reach into the zeros beyond the signal. The centered convolutions read zeros there too.
- The decoder runs faster than real time over a second at once. That is not evidence of real-time
  streaming, which needs a small latency and state carried from block to block.
- Encoding returns the latent mean only, and the model is for inference: the layers differentiate,
  but batch normalization uses recorded statistics and there is no loss.

## Stages that follow

1. **Verified weights.** Run the dump on a host with a published checkpoint, correct whatever differs
   until `RaveAutoEncoderParityTest` passes, and confirm the licence. Repeat the measurements on a GPU
   in single precision. Everything below depends on this.
2. **Streaming.** Causal padding, which the convolution layer already accepts, and *cached*
   convolutions that carry the end of one block into the next, for the strided, dilated and transposed
   forms and for the filter bank; then the encoder and decoder over one block at a time. The test is
   that block by block equals the whole signal at once. Measure latency for each block size.
3. **Latent space.** The principal components and the fidelity setting, sampling from the encoder's
   distribution, and latent manipulation such as timbre transfer.
4. **Training.** An affordable gradient for the transposed convolution (see Measurements). The
   multiscale spectral distance and the divergence for the first phase; batch normalization that
   computes statistics; the discriminator, feature matching and a frozen encoder for the adversarial
   phase.
5. **Later variants.** The published v2 and causal configurations, and quantized latents.

## Producing the reference dump

See "RAVE weights and reference dumps" in the [scripts README](../scripts/README.md).
