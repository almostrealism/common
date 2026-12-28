# AR-Stats Module

**Probability distribution utilities and statistical sampling for graphics and physics simulations.**

## Overview

The `ar-stats` module provides utilities for working with probability distributions, particularly those used in physically-based rendering, Monte Carlo simulations, and statistical modeling.

## Core Components

### DistributionFeatures

Interface providing methods for sampling from probability distributions and applying statistical transformations.

#### Discrete Distribution Sampling

Sample from discrete probability distributions using inverse transform sampling:

```java
DistributionFeatures features = new DistributionFeatures() {};

// Create a probability distribution
PackedCollection<?> probs = new PackedCollection<>(3);
probs.set(0, 0.2);  // 20% probability
probs.set(1, 0.5);  // 50% probability
probs.set(2, 0.3);  // 30% probability

// Sample an index based on probabilities
int index = features.sample(probs);  // Returns 0, 1, or 2
```

**How it works:**
- Generates a uniform random value between 0 and 1
- Finds the first index where cumulative probability exceeds that value
- Returns the sampled index

**Applications:**
- Token sampling in language models (see ML module)
- Monte Carlo sampling in graphics
- Probabilistic selection in simulations

#### Softmax Function

Convert logits to probabilities using the softmax function:

```java
CollectionProducer<?> logits = ...;

// Standard softmax with max subtraction for numerical stability
CollectionProducer<?> probs = features.softmax(logits);

// Without max subtraction (same result, but can overflow for large logits)
CollectionProducer<?> probs = features.softmax(logits, false);
```

Every element is a logit, including one equal to `0.0`.

**Masked softmax:** `softmaxIgnoreZero(logits, subtractMax)` treats every element equal
to exactly `0.0` as padding: it receives probability `0` and is excluded from the sum.
A genuine zero logit cannot be expressed with it, so use it only where zero marks an
absent element.

**Softmax Formula:**
```
softmax(x_i) = exp(x_i) / sum(exp(x_j))
```

**Numerical Stability:**
By default, the maximum value is subtracted before exponentiation to prevent overflow:
```
softmax(x_i) = exp(x_i - max(x)) / sum(exp(x_j - max(x)))
```

**Applications:**
- Final layer activation in neural networks
- Converting scores to probabilities
- Attention mechanisms in transformers

### SphericalProbabilityDistribution

Interface for probability distributions over directions on a sphere.

```java
public interface SphericalProbabilityDistribution {
    Producer<PackedCollection> getSample(Producer<PackedCollection> in, Producer<PackedCollection> orient);
}
```

**Parameters:**
- `in` - Incoming direction vector (typically normalized)
- `orient` - Surface orientation/normal vector (typically normalized)

Each is a single vector, shaped `(3)`, or a batch, shaped `(N, 3)`, for which one direction is
sampled per pair.

**Returns:**
- The computation of the sampled outgoing direction, with the shape of `orient`. A random
  distribution draws its random values as part of that computation, so each call is a new sample.

#### Use Cases

**Physically-Based Rendering:**
```java
// Define a BRDF as a spherical distribution
SphericalProbabilityDistribution brdf = new LambertianBRDF();

// Given an incoming light direction and surface normal
Producer<PackedCollection> incomingLight = vector(0.0, 0.6, 0.8);
Producer<PackedCollection> surfaceNormal = vector(0.0, 0.0, 1.0);

// Sample an outgoing reflection direction
Producer<PackedCollection> reflectedDir = brdf.getSample(incomingLight, surfaceNormal);
```

**Common Distribution Types:**
- **Lambertian (Diffuse):** Cosine-weighted hemisphere sampling
- **Specular:** Perfect mirror reflection
- **Glossy:** Distribution concentrated around specular direction
- **Transmission:** Refraction through transparent materials

### PrincipalComponents

Finds the leading principal components of a set of row vectors (the directions along which
they vary most) and projects rows onto them, the usual way to place high-dimensional vectors
in two or three dimensions for display. Every step is a `CollectionProducer` computation;
each component is found by repeated squaring of the covariance, with a fixed seed so the same
rows always give the same components.

```java
// rows: shape (n, d); keep the 3 strongest directions
PrincipalComponents pca = new PrincipalComponents(rows, 3);
PackedCollection coordinates = pca.project(cp(rows)).evaluate(); // shape (n, 3)
pca.destroy();
```

`getMean()`, `getComponents()` (unit rows, strongest first) and `getVariances()` expose the
fit. The audio module's `SimilarityLayout` uses it to build a similarity map of a sample
library.

### BRDF Interface

Interface for objects that have a Bidirectional Reflectance Distribution Function.

```java
public interface BRDF {
    SphericalProbabilityDistribution getBRDF();
    void setBRDF(SphericalProbabilityDistribution brdf);
}
```

**What is a BRDF?**

A BRDF describes how light is reflected at an opaque surface. It defines the relationship between:
- Incoming light direction
- Outgoing view direction
- Surface properties

BRDFs are fundamental to:
- Physically-based rendering
- Realistic material simulation
- Global illumination algorithms

**Example Implementation:**
```java
public class Material implements BRDF {
    private SphericalProbabilityDistribution brdf;

    public Material(SphericalProbabilityDistribution brdf) {
        this.brdf = brdf;
    }

    @Override
    public SphericalProbabilityDistribution getBRDF() {
        return brdf;
    }

    @Override
    public void setBRDF(SphericalProbabilityDistribution brdf) {
        this.brdf = brdf;
    }
}
```

## Integration with Other Modules

### ML Module

The stats module is used extensively in machine learning:

**Token Sampling:**
```java
// Convert logits to probabilities and sample
CollectionProducer<?> logits = model.forward(tokens);
CollectionProducer<?> probs = features.softmax(logits);

// Sample next token from probability distribution
PackedCollection<?> probArray = probs.get().evaluate();
int nextToken = features.sample(probArray);
```

**Temperature Scaling:**
```java
// Scale logits before softmax for controlled randomness
CollectionProducer<?> scaledLogits = logits.divide(temperature);
CollectionProducer<?> probs = features.softmax(scaledLogits);
```

### Rendering/Graphics Modules

Used for physically-based rendering and path tracing:

**Material System:**
```java
// Materials define how they reflect light via BRDFs
Material metal = new Material(new MicrofacetBRDF());
Material diffuse = new Material(new LambertianBRDF());
```

**Monte Carlo Rendering:**
```java
// Sample one direction for each of a batch of rays; incoming and normals are shaped (N, 3)
Producer<PackedCollection> directions = brdf.getSample(cp(incoming), cp(normals));
// Compose the (N, 3) directions with the computation that traces them
```

## Dependencies

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-collect</artifactId>
</dependency>
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-algebra</artifactId>
</dependency>
```

## Common Patterns

### Weighted Random Selection

```java
// Select from options with different weights
DistributionFeatures features = new DistributionFeatures() {};

PackedCollection<?> weights = new PackedCollection<>(4);
weights.set(0, 0.1);  // Option A: 10%
weights.set(1, 0.3);  // Option B: 30%
weights.set(2, 0.4);  // Option C: 40%
weights.set(3, 0.2);  // Option D: 20%

int choice = features.sample(weights);
```

### Monte Carlo Sampling

```java
// Generate samples for Monte Carlo integration
SphericalProbabilityDistribution distribution = ...;

// The same incoming direction and normal, repeated for every sample
Producer<PackedCollection> in = repeat(numSamples, cp(incoming)).reshape(numSamples, 3);
Producer<PackedCollection> orient = repeat(numSamples, cp(normal)).reshape(numSamples, 3);
PackedCollection samples = distribution.getSample(in, orient).evaluate();  // (numSamples, 3)
```

### Top-K Sampling

```java
// Sample from top-k most probable options
DistributionFeatures features = new DistributionFeatures() {};

// Get top K indices and their probabilities
PackedCollection<?> topKProbs = ...;  // Renormalized probabilities

int sampledIndex = features.sample(topKProbs);
```

## Maven Dependency

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-stats</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>
```

## License

Licensed under the Apache License, Version 2.0.
