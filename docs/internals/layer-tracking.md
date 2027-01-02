# Layer IO Tracking

This document explains how `DefaultCellularLayer` tracks input and output data during the forward pass, and how this tracking is configured for training vs inference.

## What is Layer Tracking?

When a neural network layer executes its forward pass, the input data it receives may be overwritten by subsequent operations. Backpropagation needs access to the original input to compute gradients. **Input tracking** solves this by copying the input into a dedicated buffer before the forward computation runs.

Similarly, **output tracking** copies the forward cell's result into a stable output buffer so downstream consumers can read it after the forward pass completes.

## Entry/Exit Cell Architecture

`DefaultCellularLayer` wraps the core forward cell with two additional cells:

```
Input → [Entry Cell] → [Forward Cell] → [Exit Cell] → Output
```

| Cell | Purpose |
|------|---------|
| **Entry Cell** | Optionally copies input to a tracking buffer, then forwards to the forward cell |
| **Forward Cell** | The actual computation (e.g., matrix multiply for a dense layer) |
| **Exit Cell** | Copies the forward cell's output into the output buffer |

When `getForward()` is called on a `DefaultCellularLayer`, it returns a composite cell that pushes input through the entry cell and produces output from the output buffer.

### With Input Tracking (Training Mode)

```
Input → copy to input buffer → forward(input buffer) → copy to output buffer → Output
                 ↓
         BackPropagationCell reads input buffer during backward pass
```

### Without Input Tracking (Inference Mode)

```
Input → forward(input) → copy to output buffer → Output
```

The input copy is eliminated entirely. The entry cell becomes a simple pass-through that forwards its input directly to the forward cell.

## Training vs Inference Compilation

The tracking decision is made at compilation time in `CompiledModel.compile()`:

1. **Training** (`backprop=true`): `CompiledModel` turns input tracking back on (`setInputTracking(true)`) on every `DefaultCellularLayer`, unless `Layer.ioTracking` is globally off. The `BackPropagationCell` reads the layer's *current* input buffer during the backward pass — it holds a `Supplier<PackedCollection>` (set via `setForwardInput`) that it consults each time the backward pass is pushed, rather than a buffer captured when the cell was wired. Because tracking is re-established on each backprop compile, a model compiled for inference can later be compiled for training on the same `Model`, and the backward cells still read a live buffer rather than one that was released. This does not lift the lifecycle restriction on recompiling: while a `CompiledModel` returned by an earlier compile is still in use, the `Model` it was compiled from cannot be compiled again, because an inference compile's `MemorySharingRegime` shares the memory of layer outputs and a later push of such a layer throws. Destroy the inference `CompiledModel` before compiling the same `Model` for training.
2. **Inference** (`backprop=false`): `CompiledModel` calls `setInputTracking(false)` on every `DefaultCellularLayer` before building and optimizing the forward chain. This releases the input buffer, if one was created, and `getInput()` then returns null, so the entry cell takes the pass-through path.

### How It Works

The entry cell calls `getInput()` each time it is pushed to decide its behavior:

- With input tracking enabled (training), `getInput()` returns the input buffer, creating it if this is the first time it is needed: the cell copies its input into that buffer, then forwards
- With input tracking disabled (inference), `getInput()` returns null: the cell passes its input directly to the forward cell

A layer initialized with input tracking allocates its input buffer in `init`, so a layer owns its allocations from the moment it is built; an inference compile releases that buffer, and a later training compile lets a new one be created the next time it is needed. Because the decision is made when the cell is pushed, before the graph is optimized, the optimizer only sees the branch that was taken. When tracking is disabled, the optimizer receives the simple pass-through operation and can fully optimize the forward chain without tracking overhead.

## `setInputTracking(boolean)`

`DefaultCellularLayer.setInputTracking(boolean)` updates the tracking state:

1. Updates the `inputTrackingEnabled` flag
2. Destroys the input buffer when tracking is turned off; when it is turned on, `getInput()` creates a new buffer the next time one is needed

The entry cell consults `getInput()` each time it is pushed, so no cell rebuild is needed. This must be called **before** the computation graph is optimized. `CompiledModel.compile()` ensures this by setting the tracking state before `forward.flatten().optimize()`: it calls `model.setInputTracking(false)` for an inference compile, and `model.setInputTracking(true)` for a backprop compile (unless `Layer.ioTracking` is off).

## Performance Impact

In profiled Qwen models, the input copy operations account for approximately 18% of forward pass time. Disabling tracking for inference eliminates these copies, providing a measurable speedup.

## DefaultCellularLayer vs DefaultBlock

| Feature | `DefaultCellularLayer` | `DefaultBlock` |
|---------|----------------------|----------------|
| Input tracking | Yes (configurable) | No |
| Output buffer | Yes | No |
| Entry/exit cells | Yes | No |
| Weights | Yes | Optional |
| Backpropagation | Full support | Limited |
| Use case | Trainable layers | Stateless transformations |

Use `DefaultBlock` for reshape, scale, enumerate, and other operations that don't need tracked input for gradient computation. Use `DefaultCellularLayer` (via `LayerFeatures.layer()`) for dense, norm, convolution, and other trainable layers.
