# AR-Physics Module

**Quantum and classical physics simulation framework.**

## Overview

The `ar-physics` module provides:
- **Atomic Structure** - Electrons, orbitals, shells, quantum mechanics
- **Photon Fields** - Light propagation and absorption simulation
- **Rigid Body Dynamics** - Classical mechanics state management
- **Physical Constants** - Standard constants for physics calculations

## Core Components

### Atomic Structure

**Atom** - Atomic model with electron shells:
```java
Atom nitrogen = new Atom(7, Arrays.asList(
    Shell.first(2),        // K shell: 1s²
    Shell.second(2, 3)     // L shell: 2s² 2p³
));
```

**Orbital** - Quantum orbital with energy levels:
```java
Orbital orbital_1s = Orbital.s1;
Orbital orbital_2px = Orbital.p2x;
double energy = orbital.getEnergy();
```

**Electron** - Individual electron with spin and excitation:
```java
Electron e = new Electron(Spin.Up);
e.addExcitationEnergy(excitationEv);
```

### Photon Fields

**PhotonField** - Manages photons in 3D space:
```java
public interface PhotonField {
    void addPhoton(position, direction, energyEv);
    void tick();  // Update photon positions
}
```

**Absorber** - Objects that absorb/emit photons:
```java
public interface Absorber {
    void absorb(Photon photon);
    void emit();
    double getEmitEnergy();
}
```

**Clock** - Time-stepped simulation:
```java
Clock clock = new Clock();
clock.addPhotonField(field);
clock.tick();  // Advance simulation
```

### Rigid Body Dynamics

**RigidBody** - a body with a `State` and a collision surface. The state of a body
is a `(8, 3)` collection (location, rotation, linear and angular momentum, linear and
angular velocity, force, torque) with its inverse inertia tensor, mass and restitution beside it;
the public `Vector` fields of `State` are views of those rows, and setters copy into them.
A `RigidBodySystem` holds the states of its bodies in one bank; when it is destroyed, the states
still in the bank move back into memory of their own, so the bodies stay usable.
A contact between two bodies is a computation (`RigidBody.contact`) built from their surfaces
(`surfaceDistance`, `surfaceNormal`) when at least one of them is a ball (`getContactRadius`).

**RigidBodySystem** - advances many bodies together. It moves their states into one
`(N, 8, 3)` bank and is a `Temporal` whose `tick()` is one step: the explicit Euler integration
of every body, then the force on every body together with the impulse response to every
contact (`RigidBodyFeatures`). Each update is assigned to a next-state collection and copied
back over the bank by a later operation of the step, so no simulated value is read on the host.
The host decides only the structure: which bodies take part and which pairs can touch. The time
step is set with `setTimeStep`, or computed from the speeds of the bodies by the operation
`adjustTimeStep`, which a simulation runs after each step. A `SimulationRunner` owns the loop.

```java
RigidBodySystem system = new RigidBodySystem(bodies, body -> vector(0.0, -9.8, 0.0));
system.setTimeStep(dt);
SimulationRunner runner = new SimulationRunner(system, dt);
runner.run(steps);
```

### Physical Constants

```java
PhysicalConstants.H  // Planck's constant
PhysicalConstants.C  // Speed of light
PhysicalConstants.R  // Rydberg constant
PhysicalConstants.eVtoWatts(ev)
```

## Usage Examples

### Atomic Spectroscopy

```java
// Create hydrogen atom
Atom hydrogen = new Atom(1, List.of(Shell.first(1)));

// Photon absorption
Electrons electrons = hydrogen.getValenceShell().getElectrons();
boolean absorbed = electrons.absorb(photonEnergyEv);
```

### Photon Simulation

```java
PhotonField field = new PhotonFieldImpl();
Absorber camera = new PinholeCameraAbsorber();

// Add photons
field.addPhoton(position, direction, energy);

// Simulate
Clock clock = new Clock();
clock.addPhotonField(field);
for (int i = 0; i < steps; i++) {
    clock.tick();
    camera.absorb(field);
}
```

### Rigid Body Physics

```java
RigidBody.State body = new RigidBody.State();
body.init(location, rotation, velocity, angularVelocity, force, torque, mass, inertia, restitution);

// One explicit Euler step of this body alone (a RigidBodySystem steps many at once): the
// operations are returned, to be composed with others and optimized before they are run
Process.optimized(body.update(c(deltaTime)).flatten()).get().run();
Vector newPosition = body.getLocation();
```

### Volumes

A `Volume` is a set of computations - `containment`, `intersection` (a distance and a hit
flag), `surfaceCoordinates` and `spatialCoordinates` - that compose with the graph using them.
`inside`, `intersect`, `getSurfaceCoords` and `getSpatialCoords` evaluate them for an absorber
deciding about one photon on the host; `VolumeFeatures.nearest` combines the intersections of a
volume's parts.

## Integration

- **Chemistry Module** - Elements use atomic structure
- **Space Module** - Absorbers for cameras, surfaces
- **Time Module** - Temporal interface for simulation

## Dependencies

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-physics</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>
```

## License

Licensed under the Apache License, Version 2.0.
