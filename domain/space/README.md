# Almost Realism Space Module (`ar-space`)

The Space Module provides 3D geometry primitives, scene management, mesh representation, and spatial acceleration structures for ray tracing and rendering. It implements concrete surface types that integrate with the geometry and color modules to enable complete 3D scene rendering.

## Purpose

This module exists to:

1. **Provide 3D Surface Primitives** - Spheres, planes, cylinders, meshes, and more
2. **Manage Scenes** - Organize surfaces, lights, and cameras
3. **Enable Ray Tracing** - Ray-surface intersection with spatial acceleration
4. **Support CSG Operations** - Constructive solid geometry (union, difference, intersection)
5. **Integrate Physics** - Rigid body surfaces with collision detection
6. **Optimize Rendering** - BSP trees, KdTrees, and bounding volumes

## What It Provides

### 1. Surface Primitives

```java
import org.almostrealism.primitives.*;
import org.almostrealism.color.RGB;
import org.almostrealism.algebra.Vector;

// Sphere
Sphere sphere = new Sphere(
    new Vector(0, 0, 0),      // Center
    1.0,                       // Radius
    new RGB(0.8, 0.2, 0.2)    // Color
);

// Plane
Plane plane = new Plane(
    new Vector(0, -1, 0),      // Position
    new Vector(0, 1, 0),       // Normal direction
    10.0,                      // Width
    10.0,                      // Height
    0.1                        // Thickness
);

// Cylinder
Cylinder cylinder = new Cylinder(
    new Vector(0, 0, 0),       // Center
    1.0,                        // Radius
    5.0                         // Height
);

// Cone
Cone cone = new Cone(
    new Vector(0, 0, 0),       // Base center
    1.0,                        // Base radius
    3.0                         // Height
);
```

### 2. Mesh Representation

```java
import org.almostrealism.space.Mesh;

// Create mesh
Mesh mesh = new Mesh();

// Add vertices
mesh.addVector(new Vector(0, 0, 0));  // Index 0
mesh.addVector(new Vector(1, 0, 0));  // Index 1
mesh.addVector(new Vector(0, 1, 0));  // Index 2

// Add triangle (vertex indices)
mesh.addTriangle(0, 1, 2);

// Set vertex colors
mesh.setColor(0, new RGB(1, 0, 0));   // Red
mesh.setColor(1, new RGB(0, 1, 0));   // Green
mesh.setColor(2, new RGB(0, 0, 1));   // Blue

// Set vertex normals
mesh.setNormal(0, new Vector(0, 0, 1));
mesh.setNormal(1, new Vector(0, 0, 1));
mesh.setNormal(2, new Vector(0, 0, 1));
```

### 3. Scene Management

```java
import org.almostrealism.space.Scene;
import org.almostrealism.color.Light;
import org.almostrealism.color.PointLight;
import org.almostrealism.projection.PinholeCamera;

// Create scene
Scene<ShadableSurface> scene = new Scene<>();

// Add surfaces
scene.add(sphere);
scene.add(plane);
scene.add(mesh);

// Add lights
Light light1 = new PointLight(new Vector(5, 5, 5), 1.0, new RGB(1, 1, 1));
Light light2 = new PointLight(new Vector(-5, 5, 5), 0.5, new RGB(0.7, 0.7, 1.0));
scene.addLight(light1);
scene.addLight(light2);

// Set camera
PinholeCamera camera = new PinholeCamera(
    new Vector(0, 0, -10),    // Position
    new Vector(0, 0, 1),      // Look direction
    new Vector(0, 1, 0)       // Up direction
);
scene.setCamera(camera);

// Calculate bounding volume for entire scene
BoundingSolid bounds = scene.calculateBoundingSolid();
```

### 4. Surface Properties and Materials

```java
import org.almostrealism.space.AbstractSurface;
import org.almostrealism.color.computations.*;

AbstractSurface surface = sphere;  // or any AbstractSurface subclass

// Basic properties
surface.setColor(new RGB(0.8, 0.1, 0.1));
surface.setIndexOfRefraction(1.5);          // For glass, water, etc.
surface.setReflectedPercentage(0.8);        // 80% reflection
surface.setRefractedPercentage(0.2);        // 20% refraction
surface.setAbsorbtionCoefficient(0.05);     // Light absorption

// Shading
surface.addShader(new DiffuseShader());
surface.addShader(new HighlightShader());
surface.setShadeBack(true);                 // Render backfaces

// Transparency
surface.setTransmitAbsorb(true);
```

### 5. Constructive Solid Geometry (CSG)

```java
import org.almostrealism.primitives.CSG;

Sphere sphere1 = new Sphere(new Vector(-0.5, 0, 0), 1.0, new RGB(1, 0, 0));
Sphere sphere2 = new Sphere(new Vector(0.5, 0, 0), 1.0, new RGB(0, 1, 0));

// Union (combine shapes)
CSG union = new CSG(sphere1, sphere2, CSG.UNION);

// Difference (subtract sphere2 from sphere1)
CSG difference = new CSG(sphere1, sphere2, CSG.DIFFERENCE);

// Intersection (only overlapping region)
CSG intersection = new CSG(sphere1, sphere2, CSG.INTERSECTION);
```

### 6. Physics-Enabled Surfaces

```java
import org.almostrealism.primitives.*;
import org.almostrealism.physics.RigidBody;

// Rigid sphere with physics
RigidSphere rigidSphere = new RigidSphere(
    new Vector(0, 5, 0),       // Position
    1.0,                        // Radius
    new RGB(0.5, 0.5, 0.8)
);

// Set mass and inertia
rigidSphere.setMass(10.0);
rigidSphere.calculateInertialTensor();

// Apply forces
rigidSphere.addForce(new Vector(0, -9.8, 0));  // Gravity

// Rigid plane
RigidPlane ground = new RigidPlane(
    new Vector(0, -10, 0),
    new Vector(0, 1, 0),
    100.0, 100.0, 1.0
);
```

## Key Classes

### AbstractSurface

```java
public abstract class AbstractSurface extends TriangulatableGeometry
    implements ShadableSurface, RGBFeatures, Porous {

    // Material properties
    public void setColor(RGB color);
    public void setIndexOfRefraction(double ior);
    public void setReflectedPercentage(double percent);
    public void setRefractedPercentage(double percent);

    // Shading
    public void addShader(Shader shader);
    public void setShadeBack(boolean shade);

    // Geometry
    public abstract ContinuousField intersectAt(Producer<Ray> ray);
    public abstract BoundingSolid calculateBoundingSolid();
    public abstract Mesh triangulate();
}
```

### Scene

```java
public class Scene<T extends ShadableSurface> extends SurfaceList<T> {
    public void setCamera(Camera camera);
    public Camera getCamera();

    public void addLight(Light light);
    public void setLights(List<Light> lights);
    public List<Light> getLights();

    public void add(T surface);
    public List<T> getSurfaces();

    public BoundingSolid calculateBoundingSolid();
    public Scene<T> clone();
}
```

### Mesh

```java
public class Mesh extends AbstractSurface {
    public void addVector(Vector v);                  // Add vertex
    public void addTriangle(int i1, int i2, int i3); // Add triangle by indices

    public void setColor(int index, RGB color);       // Per-vertex color
    public void setNormal(int index, Vector normal);  // Per-vertex normal

    public int getCount();                            // Number of vertices
    public Vector getVector(int index);               // Get vertex position
    public Triangle getTriangle(int index);           // Get triangle

    public ContinuousField intersectAt(Producer<Ray> ray);  // Ray intersection
}
```

### Triangle

```java
public class Triangle extends AbstractSurface implements ParticleGroup, TriangleFeatures {
    public Triangle(Vector p1, Vector p2, Vector p3);
    public Triangle(Vector p1, Vector p2, Vector p3, RGB color);

    public void setInterpolateVertexColor(boolean vcolor); // Blend per-vertex colors
    public void setSmooth(boolean s);                      // Blend per-vertex normals

    // Barycentric weights of a local-space point (TriangleFeatures.barycentricWeights)
    public CollectionProducer barycentricWeights(Producer<PackedCollection> point);
    public Producer<PackedCollection> getValueAt(Producer<PackedCollection> point);
    public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> p);
    public ContinuousField intersectAt(Producer ray);
}
```

Interpolation is opt-in. Without `setInterpolateVertexColor(true)`, `getValueAt` returns the base
color; without `setSmooth(true)`, `getNormalAt` returns the face normal. When enabled, each is a
single producer graph that blends per-vertex values with `TriangleFeatures.barycentricBlend`,
reading them from their storage rather than from a copy, so a value changed after the producer is
built is seen when it is evaluated. Where that storage is depends on how the triangle was built:

- A standalone triangle (built from `Vector` positions) reads colors and normals from its
  `Vertex` objects (`Vertex.getColor()` and `getNormal()` return the vertex's own storage).
- A mesh triangle (built from indices into a `Mesh.VertexData`) reads colors from
  `Mesh.VertexData.getColor(int)`. Smooth normals are not interpolated for a mesh triangle;
  `getNormalAt` returns the face normal even when `setSmooth(true)` is set.

Producers must be rebuilt after `setVertices(...)`, which replaces the vertex objects.

## Spatial Acceleration

### BSP Tree (Binary Space Partitioning)

```java
import org.almostrealism.space.SpacePartition;

// Partition surfaces for faster ray tracing
SpacePartition<ShadableSurface> partition = new SpacePartition<>(
    surfaces,
    4  // Max depth
);

// Closest intersection over every surface the loaded tree holds
ContinuousField intersection = partition.intersectAt(ray);
```

Intersection with a loaded tree does not yet cull subtrees: the ray is a `Producer` whose
value is unknown while the graph is built, so every surface in the tree is tested. Culling
by the side of a splitting plane would require a tree traversal expressed in the graph.

### KdTree (Spatial Indexing)

```java
// Mesh automatically uses KdTree for vertex lookups
Mesh mesh = new Mesh();
mesh.addVector(vertex1);
mesh.addVector(vertex2);
// ... many vertices ...

// Internally uses KdTree for efficient nearest-neighbor queries
```

### Bounding Volume Hierarchy (BVH)

```java
import org.almostrealism.space.BoundingVolumeHierarchy;

// A host-built BVH over a mesh's triangles accelerates ray-triangle intersection
// by pruning triangles whose bounding box a ray cannot reach. MeshData owns the
// hierarchy over its own triangles and builds it on demand.

// Accelerated closest hit — identical result to the linear scan, far fewer triangles tested.
Pair hit = meshData.evaluateIntersectionAccelerated(ray, args);

// A standalone hierarchy from (T, 6) per-triangle bounds, e.g. for host-side analysis:
BoundingVolumeHierarchy bvh = BoundingVolumeHierarchy.build(
        meshTriangleBounds(cp(meshData), meshData.getCount()).evaluate());
```

`candidates(ox, oy, oz, dx, dy, dz)` returns the triangles a ray could hit (conservative, so
it always contains the truly-closest triangle). The linear scan is a Producer graph,
`TriangleFeatures.closestMeshIntersection`, that intersects a whole `(R, 6)` ray batch with every
triangle and reduces to the `(R, 2)` closest hits in one evaluation; the accelerated path runs the
same graph over only a ray's candidates, so results match bit-for-bit. `CachedMeshIntersectionKernel` takes an `accelerated` flag, and `Mesh.intersectAt`
routes through `MeshData`'s hierarchy when `Mesh.enableAcceleratedIntersection` is set (off by
default, keeping the linear scan the reference). See
[regular-grid-surface-and-mesh-acceleration.md](../../docs/internals/regular-grid-surface-and-mesh-acceleration.md).

### Regular Grid Surfaces

```java
// Tessellate a height field into renderable geometry on the device, in one kernel.
// MeshFeatures.gridSurface(...) returns the triangle-buffer producer; evaluate it at the boundary.
MeshData md = new MeshData(2 * (nx - 1) * (ny - 1));
gridSurface(heights, nx, ny, origin, spacingX, spacingZ).get().into(md.traverse(1)).evaluate();

// Vertex-list mesh for inspection / GTS export; heights is an (nx, ny) PackedCollection and
// the node positions are computed by one kernel into an (nx*ny, 3) tensor.
Mesh mesh = Mesh.gridSurface(heightCollection, origin, spacingX, spacingZ);
```

A single-valued height field `h(x, z)` maps to a regular triangle grid (two triangles per cell).
`TriangleFeatures.regularGridSurfacePoints` / `regularGridSurfaceNormals` build the triangle
buffer and per-vertex gradient normals as Producer graphs, so a per-frame rebuild is one kernel.

### Cached Intersection

```java
// Mesh uses CachedMeshIntersectionKernel for performance
// - Caches intersection results
// - Batch dimension-aware
// - Returns cached values for repeated queries (same pixel)
```

## Ray Tracing Integration

```java
// Complete rendering pipeline
Scene<ShadableSurface> scene = buildScene();

// Render using ray tracing (in render module)
RayIntersectionEngine engine = new RayIntersectionEngine(scene, fogParams);
RayTracedScene rayTracedScene = new RayTracedScene(engine, camera, params);

// Render image
OutputLine output = rayTracedScene.renderLine(y);  // Render scanline
```

## Common Patterns

### Pattern 1: Building a Complete Scene

```java
// Create scene
Scene<ShadableSurface> scene = new Scene<>();

// Ground plane
Plane ground = new Plane(
    new Vector(0, -5, 0),
    new Vector(0, 1, 0),
    100, 100, 1
);
ground.setColor(new RGB(0.3, 0.3, 0.3));
ground.addShader(new DiffuseShader());
scene.add(ground);

// Reflective sphere
Sphere sphere = new Sphere(new Vector(0, 0, 0), 2.0, new RGB(0.8, 0.2, 0.2));
sphere.setReflectedPercentage(0.5);
sphere.addShader(new DiffuseShader());
sphere.addShader(new HighlightShader());
scene.add(sphere);

// Lighting
PointLight keyLight = new PointLight(new Vector(10, 10, -10), 1.0, new RGB(1, 1, 1));
keyLight.setAttenuationCoefficients(0, 0, 0.01);
scene.addLight(keyLight);

// Camera
PinholeCamera camera = new PinholeCamera(
    new Vector(0, 0, -15),
    new Vector(0, 0, 1),
    new Vector(0, 1, 0)
);
camera.setFocalLength(35);
scene.setCamera(camera);
```

### Pattern 2: Creating Complex Meshes

```java
Mesh mesh = new Mesh();

// Add vertices in a grid
for (int y = 0; y < rows; y++) {
    for (int x = 0; x < cols; x++) {
        mesh.addVector(new Vector(x, 0, y));
    }
}

// Add triangles for grid
for (int y = 0; y < rows - 1; y++) {
    for (int x = 0; x < cols - 1; x++) {
        int i0 = y * cols + x;
        int i1 = i0 + 1;
        int i2 = i0 + cols;
        int i3 = i2 + 1;

        mesh.addTriangle(i0, i1, i2);  // Lower triangle
        mesh.addTriangle(i1, i3, i2);  // Upper triangle
    }
}

// Set normals
for (int i = 0; i < mesh.getCount(); i++) {
    mesh.setNormal(i, new Vector(0, 1, 0));
}
```

### Pattern 3: CSG Modeling

```java
// Create a sphere with a hole

// Outer sphere
Sphere outer = new Sphere(new Vector(0, 0, 0), 2.0, new RGB(0.8, 0.8, 0.8));

// Inner sphere (hole)
Sphere inner = new Sphere(new Vector(0, 0, 0), 1.5, new RGB(0.5, 0.5, 0.5));

// Hollow sphere = outer - inner
CSG hollowSphere = new CSG(outer, inner, CSG.DIFFERENCE);

scene.add(hollowSphere);
```

### Pattern 4: Triangulating Primitives

```java
// Convert primitive to mesh for export or GPU rendering
Sphere sphere = new Sphere(new Vector(0, 0, 0), 1.0, new RGB(1, 0, 0));

// Triangulate with default resolution
Mesh mesh = sphere.triangulate();

// Now mesh can be exported or rendered differently
```

### Pattern 5: Physics Simulation

```java
// Create physics scene: a body takes its location, rotation, linear and angular velocity,
// force, torque, mass and restitution, and a sphere also its radius and vertex sampling
Vector zero = new Vector(0.0, 0.0, 0.0);
RigidSphere ball = new RigidSphere(new Vector(0.0, 10.0, 0.0),
    zero, zero, zero, zero, zero, 5.0, 0.8, 1.0, 4);
RigidPlane ground = new RigidPlane(zero, zero, zero, zero, zero, zero, 1.0e6, 0.8);

// Gravity acts on the ball; the ground is heavy enough to barely move when it is hit
RigidBodySystem system = new RigidBodySystem(List.of(ball, ground),
    body -> body == ball ? vector(0.0, -9.8 * 5.0, 0.0) : zeros(shape(3)));

// Each step integrates every body and responds to every contact; the runner owns the loop
double dt = 0.016;  // 60 FPS
system.setTimeStep(dt);
SimulationRunner runner = new SimulationRunner(system, dt);
runner.run(120);
runner.destroy();
```

## Volume and Distance Estimation

```java
// Sphere implements DistanceEstimator
public interface DistanceEstimator {
    CollectionProducer estimateDistance(Producer<PackedCollection> ray);
}

// Ray marching composes the estimate, so a whole march is one graph
Sphere sphere = new Sphere(...);
CollectionProducer distance = sphere.estimateDistance(cp(ray));

// Volume interface for solid regions
public interface Volume<T> {
    // 1 inside, 0 outside
    CollectionProducer containment(Producer<PackedCollection> point);
    // The distance along the line, and a flag that is 1 for a hit and 0 for a miss
    CollectionProducer intersection(Producer<PackedCollection> point, Producer<PackedCollection> direction);
}
```

### Photon-absorber volumes and BRDFs

The photon-absorber simulation (`AbsorberHashSet` and `DefaultPhotonField` in `ar-render`) confines
absorbers to `Volume`s and chooses re-emission directions with `SphericalProbabilityDistribution`s:

- **Volumes** (`org.almostrealism.primitives`): `Plane` (a slab), `SphericalVolume` (a solid ball,
  not to be confused with the `Sphere` surface) and `BoxVolume` (six `Plane` walls of a hollow
  box). When nothing is ahead the hit flag of `intersection` is zero, and the host form
  `intersect` returns `Volume.MISS`.
- **`SpecularAbsorber`** (`org.almostrealism.primitives`): absorbs photons inside its volume,
  optionally filtered by wavelength, and re-emits each one after a delay in a direction chosen by
  its BRDF.
- **BRDFs** (`org.almostrealism.space.distribution`): `ReflectiveProbabilityDistribution` (mirror),
  `RefractiveProbabilityDistribution` (Snell's law), `UniformHemisphericalDistribution` and
  `OverlayBRDF` (a sum of others), all built on `DirectionDistribution`, which documents the
  argument conventions.

## Integration with Other Modules

### Geometry Module
- Uses **Ray**, **Camera**, **TransformMatrix**, **BoundingSolid**
- Implements **Intersectable** for ray-surface intersection
- Extends **BasicGeometry** for position/rotation/scale

### Color Module
- Implements **ShadableSurface** for rendering
- Uses **Shader** for lighting models
- Uses **Light** for scene illumination
- Uses **RGB** for surface colors

### Physics Module
- **RigidSphere**, **RigidPlane** integrate rigid body dynamics
- Collision detection via ray intersection
- Mass and inertia tensor calculations

### Graph Module
- **KdTree** for spatial indexing (from graph module)

## Dependencies

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-geometry</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>

<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-color</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>

<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-physics</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>

<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-graph</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>
```

## Maven Dependency

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-space</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>
```

## Further Reading

- See **ar-geometry** module for Ray, Camera, and intersection concepts
- See **ar-color** module for Shader, Light, and rendering
- See **ar-render** module for complete ray tracing pipeline
- See **ar-physics** module for rigid body dynamics
