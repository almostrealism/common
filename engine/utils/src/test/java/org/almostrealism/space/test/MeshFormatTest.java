/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.space.test;

import org.almostrealism.algebra.Vector;
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.space.DefaultVertexData;
import org.almostrealism.space.Mesh;
import org.almostrealism.space.MeshSource;
import org.almostrealism.space.Scene;
import org.almostrealism.space.SurfaceGroup;
import org.almostrealism.space.Triangle;
import org.almostrealism.space.format.GtsResource;
import org.almostrealism.space.format.MeshFile;
import org.almostrealism.space.format.MeshResource;
import org.almostrealism.space.format.ModelData;
import org.almostrealism.space.format.ObjResource;
import org.almostrealism.space.format.PlyResource;
import org.almostrealism.space.format.RawResource;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Tests reading, and for GTS writing, the mesh and scene formats in
 * {@code org.almostrealism.space.format}.
 */
public class MeshFormatTest extends TestSuiteBase implements GridIndexFeatures {
	/** The corners of a unit square in the z = 0 plane. */
	private static final double[][] SQUARE = {{0, 0, 0}, {1, 0, 0}, {1, 1, 0}, {0, 1, 0}};

	/** The two triangles that cover {@link #SQUARE}. */
	private static final int[][] SQUARE_TRIANGLES = {{0, 1, 2}, {0, 2, 3}};

	/** Java Beans XML whose root object is {@code null}. */
	private static final String NULL_XML = "<java version=\"1.0\"><null/></java>";

	/**
	 * Returns the unit square as a list-based mesh.
	 *
	 * @return the mesh
	 */
	private static Mesh square() {
		Vector[] points = Arrays.stream(SQUARE).map(p -> new Vector(p[0], p[1], p[2])).toArray(Vector[]::new);
		return new Mesh(points, SQUARE_TRIANGLES);
	}

	/**
	 * Asserts that a list-based mesh is the unit square, with each triangle's corners in any
	 * order, since a format may change the winding.
	 *
	 * @param mesh the mesh to check
	 */
	private void assertSquare(Mesh mesh) {
		Vector[] v = mesh.getVectors();
		Assert.assertEquals(SQUARE.length, v.length);

		for (int i = 0; i < SQUARE.length; i++) {
			Assert.assertArrayEquals(SQUARE[i], new double[] { v[i].getX(), v[i].getY(), v[i].getZ() }, 1e-9);
		}

		int[][] t = mesh.getTriangleData();
		Assert.assertEquals(SQUARE_TRIANGLES.length, t.length);

		for (int i = 0; i < t.length; i++) {
			Assert.assertEquals("triangle " + i, corners(SQUARE_TRIANGLES[i]), corners(t[i]));
		}
	}

	/**
	 * Returns a stream of the given text.
	 *
	 * @param text the text
	 * @return the stream
	 */
	private static ByteArrayInputStream stream(String text) {
		return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
	}

	/** A mesh written as GTS reads back as the same mesh. */
	@Test(timeout = 60000)
	public void gtsRoundTrip() throws IOException {
		GtsResource gts = new GtsResource.MeshTranscoder().transcode(new MeshResource(square()));
		assertSquare(new GtsResource.MeshReader().transcode(gts).getMesh());
	}

	/** GTS indices start at 1, so the first edge of the written square joins vertices 1 and 2. */
	@Test(timeout = 60000)
	public void gtsIndicesStartAtOne() {
		GtsResource gts = new GtsResource.MeshTranscoder().transcode(new MeshResource(square()));
		String[] lines = new String(gts.getData(), StandardCharsets.UTF_8).split("\n");

		Assert.assertEquals("4 6 2", lines[1]);
		Assert.assertEquals("1 2", lines[2 + SQUARE.length]);
		Assert.assertEquals("1 2 3", lines[2 + SQUARE.length + 6]);
	}

	/**
	 * Reading GTS into a non-empty initial mesh appends the vertices and offsets the triangle
	 * indices past the existing ones, so the triangles reference the data just read.
	 */
	@Test(timeout = 60000)
	public void gtsInitialMeshOffset() throws IOException {
		GtsResource gts = new GtsResource.MeshTranscoder().transcode(new MeshResource(square()));

		Mesh initial = new Mesh();
		initial.addVector(new Vector(9, 9, 9));

		GtsResource.MeshReader reader = new GtsResource.MeshReader();
		reader.setInitialMesh(initial);
		Mesh mesh = reader.transcode(gts).getMesh();

		Vector[] v = mesh.getVectors();
		Assert.assertEquals(1 + SQUARE.length, v.length);

		int[][] t = mesh.getTriangleData();
		Assert.assertEquals(SQUARE_TRIANGLES.length, t.length);

		for (int i = 0; i < t.length; i++) {
			Set<Integer> expected = new HashSet<>();
			for (int corner : SQUARE_TRIANGLES[i]) expected.add(corner + 1);
			Assert.assertEquals("triangle " + i, expected, corners(t[i]));
		}
	}

	/**
	 * OBJ vertices and faces are read, comments and texture coordinates are ignored, and only
	 * the first three corners of a larger face are used.
	 */
	@Test(timeout = 60000)
	public void obj() throws IOException {
		String obj = "# square\n"
				+ "v 0 0 0\nv 1 0 0\nv 1 1 0\nv 0 1 0\n"
				+ "vt 0 0\n"
				+ "f 1/1 2/1 3/1\n"
				+ "f 1 3 4 2\n";

		assertSquare(new ObjResource.MeshReader().transcode(new ObjResource(stream(obj))).getMesh());
	}

	/**
	 * Reading GTS into an initial mesh that has a mesh source still offsets the triangle indices
	 * past its existing vertices. The initial mesh holds one vertex, so the square's corners land
	 * at indices 1 to 4 and its triangles (0, 1, 2) and (0, 2, 3) become (1, 2, 3) and (1, 3, 4).
	 */
	@Test(timeout = 60000)
	public void gtsInitialMeshWithSourceOffset() throws IOException {
		GtsResource gts = new GtsResource.MeshTranscoder().transcode(new MeshResource(square()));

		Mesh initial = new Mesh();
		initial.addVector(new Vector(9, 9, 9));
		initial.setMeshSource(new MeshSource() { });

		GtsResource.MeshReader reader = new GtsResource.MeshReader();
		reader.setInitialMesh(initial);
		Mesh mesh = reader.transcode(gts).getMesh();

		Assert.assertEquals(1 + SQUARE.length, mesh.countNodes());

		// getTriangleData() hides the data of a mesh with a source, so ask for it explicitly
		int[][] t = mesh.getTriangleData(true);
		Assert.assertEquals(SQUARE_TRIANGLES.length, t.length);

		for (int i = 0; i < t.length; i++) {
			Set<Integer> expected = new HashSet<>();
			for (int corner : SQUARE_TRIANGLES[i]) expected.add(corner + 1);
			Assert.assertEquals("triangle " + i, expected, corners(t[i]));
		}
	}

	/**
	 * A negative OBJ face index counts back from the last vertex read: after the four corners of
	 * the square, -4 is the first corner (index 0) and -1 the last (index 3), so the faces
	 * {@code f -4 -3 -2} and {@code f -4 -2 -1} are the square's triangles (0, 1, 2) and (0, 2, 3).
	 */
	@Test(timeout = 60000)
	public void objNegativeIndicesCountBack() throws IOException {
		String obj = "v 0 0 0\nv 1 0 0\nv 1 1 0\nv 0 1 0\n"
				+ "f -4 -3 -2\n"
				+ "f -4/1 -2/1 -1/1\n";

		assertSquare(new ObjResource.MeshReader().transcode(new ObjResource(stream(obj))).getMesh());
	}

	/**
	 * OBJ indices start at 1, so a face that refers to vertex 0 is invalid and is skipped,
	 * leaving only the valid face (1, 2, 3), which is the square's first triangle (0, 1, 2).
	 */
	@Test(timeout = 60000)
	public void objZeroIndexIsSkipped() throws IOException {
		String obj = "v 0 0 0\nv 1 0 0\nv 1 1 0\nv 0 1 0\n"
				+ "f 0 1 2\n"
				+ "f 1 2 3\n";

		Mesh mesh = new ObjResource.MeshReader().transcode(new ObjResource(stream(obj))).getMesh();
		int[][] t = mesh.getTriangleData();
		Assert.assertEquals(1, t.length);
		Assert.assertEquals(corners(SQUARE_TRIANGLES[0]), corners(t[0]));
	}

	/**
	 * A face that refers to a vertex past the last one in the file is skipped, leaving only
	 * the valid face (1, 2, 3), which is the square's first triangle (0, 1, 2).
	 */
	@Test(timeout = 60000)
	public void objIndexPastLastVertexIsSkipped() throws IOException {
		String obj = "v 0 0 0\nv 1 0 0\nv 1 1 0\nv 0 1 0\n"
				+ "f 1 2 99\n"
				+ "f 1 2 3\n";

		Mesh mesh = new ObjResource.MeshReader().transcode(new ObjResource(stream(obj))).getMesh();
		int[][] t = mesh.getTriangleData();
		Assert.assertEquals(1, t.length);
		Assert.assertEquals(corners(SQUARE_TRIANGLES[0]), corners(t[0]));
	}

	/** An ASCII PLY header, vertex list and face list are read into vertex data. */
	@Test(timeout = 60000)
	public void ply() throws IOException {
		String ply = "ply\nformat ascii 1.0\n"
				+ "element vertex 4\nproperty float x\nproperty float y\nproperty float z\n"
				+ "element face 2\nproperty list uchar int vertex_indices\nend_header\n"
				+ "0 0 0\n1 0 0\n1 1 0\n0 1 0\n"
				+ "3 0 1 2\n3 0 2 3\n";

		PlyResource r = new PlyResource();
		r.load(ply.getBytes(StandardCharsets.UTF_8), 0, ply.length());

		DefaultVertexData data = (DefaultVertexData) new PlyResource.MeshReader().transcode(r).getMesh().getVertexData();
		Assert.assertEquals(4, data.getVertexCount());
		Assert.assertEquals(1.0, data.getX(2), 1e-6);
		Assert.assertEquals(1.0, data.getY(2), 1e-6);
		Assert.assertEquals(2, data.getTriangleCount());
		Assert.assertArrayEquals(SQUARE_TRIANGLES[1], data.getTriangle(1));
	}

	/** RAW lines of nine coordinates are triangles, and a malformed line is skipped. */
	@Test(timeout = 60000)
	public void rawTriangles() throws IOException {
		String raw = "# two triangles\n"
				+ "0 0 0 1 0 0 1 1 0\n"
				+ "not a triangle\n"
				+ "0 0 0 1 1 0 0 1 0\n";

		Assert.assertEquals(2, rawScene(raw).size());
	}

	/** The RAW point-and-polygon layout indexes its points from 0. */
	@Test(timeout = 60000)
	public void rawPolygons() throws IOException {
		String raw = "4 2\n0 0 0\n1 0 0\n1 1 0\n0 1 0\n0 1 2\n0 2 3\n";

		Scene<Triangle> scene = rawScene(raw);
		Assert.assertEquals(2, scene.size());

		Vector[] corners = scene.get(1).getVertices();
		Assert.assertEquals(1.0, corners[1].getX(), 1e-9);
		Assert.assertEquals(1.0, corners[2].getY(), 1e-9);
	}

	/**
	 * Reads RAW text into a scene.
	 *
	 * @param raw the RAW text
	 * @return the scene of triangles
	 * @throws IOException if the text cannot be read
	 */
	private static Scene<Triangle> rawScene(String raw) throws IOException {
		RawResource r = new RawResource();
		r.load(raw.getBytes(StandardCharsets.UTF_8), 0, raw.length());
		return new RawResource.SceneReader().transcode(r).getScene();
	}

	/**
	 * Reads a one-triangle ASCII PLY into a vertex-data mesh.
	 *
	 * @return the mesh
	 * @throws IOException if the text cannot be read
	 */
	private static Mesh plyTriangle() throws IOException {
		String ply = "ply\nformat ascii 1.0\n"
				+ "element vertex 3\nproperty float x\nproperty float y\nproperty float z\n"
				+ "element face 1\nproperty list uchar int vertex_indices\nend_header\n"
				+ "0 0 0\n1 0 0\n0 1 0\n"
				+ "3 0 1 2\n";

		PlyResource r = new PlyResource();
		r.load(ply.getBytes(StandardCharsets.UTF_8), 0, ply.length());
		return new PlyResource.MeshReader().transcode(r).getMesh();
	}

	/** A mesh built from vertex data answers the list-based queries from that data. */
	@Test(timeout = 60000)
	public void vertexDataMeshAnswersQueries() throws IOException {
		Mesh m = plyTriangle();

		Assert.assertEquals(3, m.countNodes());
		Assert.assertEquals(1, m.getSurfaceCount());
		Assert.assertEquals(1, m.getTriangles().length);
		Assert.assertEquals(3, m.getVectors(true).length);
		Assert.assertArrayEquals(new int[] { 0, 1, 2 }, m.getTriangleData(true)[0]);
		Assert.assertEquals(1, m.indexOf(new Vector(1.0, 0.0, 0.0)));
		Assert.assertEquals(2, m.indexOf(new Vector(0.0, 1.0, 0.0)));
	}

	/** A mesh read from PLY can be written as GTS. */
	@Test(timeout = 60000)
	public void vertexDataMeshExportsToGts() throws IOException {
		GtsResource gts = new GtsResource.MeshTranscoder().transcode(new MeshResource(plyTriangle()));
		String[] lines = new String(gts.getData(), StandardCharsets.UTF_8).split("\n");
		Assert.assertEquals("3 3 1", lines[1]);

		Mesh back = new GtsResource.MeshReader().transcode(gts).getMesh();
		Assert.assertEquals(3, back.countNodes());
		Assert.assertEquals(1, back.getSurfaceCount());
	}

	/** A group of surfaces holding a vertex-data mesh can be triangulated. */
	@Test(timeout = 60000)
	public void surfaceGroupTriangulatesVertexDataMesh() throws IOException {
		Mesh m = plyTriangle();
		SurfaceGroup<Mesh> group = new SurfaceGroup<>(new Mesh[] { m });
		Mesh result = group.triangulate();
		Assert.assertEquals(3, result.countNodes());
		Assert.assertEquals(1, result.getSurfaceCount());
	}

	/** A mesh file that cannot be read reports it with an exception instead of returning null. */
	@Test(timeout = 60000)
	public void meshFileMissingFileThrows() {
		MeshFile f = new MeshFile();
		f.setFile("/nonexistent/mesh-file.gts");
		f.setFormat(ModelData.GTSEncoding);
		Assert.assertThrows(UncheckedIOException.class, f::getSurface);
	}

	/** A mesh file in an unsupported format reports it with an exception. */
	@Test(timeout = 60000)
	public void meshFileUnsupportedFormatThrows() throws IOException {
		File file = File.createTempFile("mesh", ".dat");
		file.deleteOnExit();

		MeshFile f = new MeshFile();
		f.setFile(file.getPath());
		f.setFormat(-1);
		Assert.assertThrows(IllegalArgumentException.class, f::getSurface);
	}

	/** A mesh file holding RAW triangles is triangulated into a mesh. */
	@Test(timeout = 60000)
	public void meshFileRawTrianglesBecomeMesh() throws IOException {
		File file = File.createTempFile("mesh", ".raw");
		file.deleteOnExit();
		Files.write(file.toPath(), "0 0 0 1 0 0 1 1 0\n0 0 0 1 1 0 0 1 0\n".getBytes(StandardCharsets.UTF_8));

		MeshFile f = new MeshFile();
		f.setFile(file.getPath());
		f.setFormat(ModelData.RAWEncoding);

		Mesh m = (Mesh) f.getSurface();
		Assert.assertEquals(2, m.getSurfaceCount());
		Assert.assertEquals(6, m.countNodes());
	}

	/** Decoding a surface from a RAW stream returns every triangle, in order, as one group. */
	@Test(timeout = 60000)
	public void decodeSurfaceGroupsRawTriangles() throws IOException {
		byte[] raw = "0 0 0 1 0 0 1 1 0\n0 0 0 1 1 0 0 1 0\n".getBytes(StandardCharsets.UTF_8);
		ShadableSurface s = ModelData.decodeSurface(
				new ByteArrayInputStream(raw), ModelData.RAWEncoding, null, null);

		Assert.assertTrue(s instanceof SurfaceGroup);
		ShadableSurface[] members = ((SurfaceGroup<?>) s).getSurfaces();
		Assert.assertEquals(2, members.length);

		Vector[] v = ((Triangle) members[0]).getVertices();
		Assert.assertEquals(1.0, v[1].getX(), 1e-6);
		Assert.assertEquals(1.0, v[2].getY(), 1e-6);

		Vector[] w = ((Triangle) members[1]).getVertices();
		Assert.assertEquals(1.0, w[1].getY(), 1e-6);
		Assert.assertEquals(1.0, w[2].getY(), 1e-6);
		Assert.assertEquals(0.0, w[2].getX(), 1e-6);
	}

	/** A mesh file and a stream holding the same RAW data load the same mesh. */
	@Test(timeout = 60000)
	public void meshFileAndStreamDecodeTheSameMesh() throws IOException {
		byte[] raw = "0 0 0 1 0 0 1 1 0\n0 0 0 1 1 0 0 1 0\n".getBytes(StandardCharsets.UTF_8);
		File file = File.createTempFile("mesh", ".raw");
		file.deleteOnExit();
		Files.write(file.toPath(), raw);

		MeshFile f = new MeshFile();
		f.setFile(file.getPath());
		f.setFormat(ModelData.RAWEncoding);
		Mesh fromFile = (Mesh) f.getSurface();

		Mesh fromStream = ((SurfaceGroup<?>) ModelData.decodeSurface(
				new ByteArrayInputStream(raw), ModelData.RAWEncoding, null, null)).triangulate();

		Assert.assertEquals(fromStream.getSurfaceCount(), fromFile.getSurfaceCount());
		Assert.assertEquals(fromStream.countNodes(), fromFile.countNodes());
	}

	/** Decoding a scene in an unsupported encoding is rejected instead of returning null. */
	@Test(timeout = 60000)
	public void decodeSceneUnsupportedEncodingThrows() {
		Assert.assertThrows(IllegalArgumentException.class, () -> ModelData.decodeScene(
				new ByteArrayInputStream(new byte[0]), -1, null));
	}

	/** Decoding a surface in an unsupported encoding is rejected. */
	@Test(timeout = 60000)
	public void decodeSurfaceUnsupportedEncodingThrows() {
		Assert.assertThrows(IllegalArgumentException.class, () -> ModelData.decodeSurface(
				new ByteArrayInputStream(new byte[0]), -1, null, null));
	}

	/** Decoding a surface from a stream holding no surfaces is rejected. */
	@Test(timeout = 60000)
	public void decodeSurfaceEmptySceneThrows() {
		Assert.assertThrows(IllegalArgumentException.class, () -> ModelData.decodeSurface(
				new ByteArrayInputStream(new byte[0]), ModelData.RAWEncoding, null, null));
	}

	/** Decoding a surface from XML whose root object is null is rejected instead of returning null. */
	@Test(timeout = 60000)
	public void decodeSurfaceNullXmlThrows() {
		IllegalArgumentException e = Assert.assertThrows(IllegalArgumentException.class,
				() -> ModelData.decodeSurface(stream(NULL_XML), ModelData.XMLEncoding, null, null));
		Assert.assertEquals("No surface was decoded from the data", e.getMessage());
	}

	/** Decoding a surface from XML returns the surface the XML holds. */
	@Test(timeout = 60000)
	public void decodeSurfaceXmlReturnsSurface() throws IOException {
		ShadableSurface s = ModelData.decodeSurface(stream(
				"<java version=\"1.0\"><object class=\"org.almostrealism.space.Mesh\"/></java>"),
				ModelData.XMLEncoding, null, null);
		Assert.assertTrue(s instanceof Mesh);
	}

	/** A mesh file holding XML that decodes to null reports it with an exception, not an NPE. */
	@Test(timeout = 60000)
	public void meshFileNullXmlThrows() throws IOException {
		File file = File.createTempFile("mesh", ".xml");
		file.deleteOnExit();
		Files.write(file.toPath(), NULL_XML.getBytes(StandardCharsets.UTF_8));

		MeshFile f = new MeshFile();
		f.setFile(file.getPath());
		f.setFormat(ModelData.XMLEncoding);
		IllegalArgumentException e = Assert.assertThrows(IllegalArgumentException.class, f::getSurface);
		Assert.assertEquals("No surface was decoded from the data", e.getMessage());
	}

	/** Triangulating a triangle gives a one-triangle mesh over its three vertices. */
	@Test(timeout = 60000)
	public void triangleTriangulatesToOneTriangleMesh() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0), new Vector(2.0, 0.0, 0.0),
				new Vector(0.0, 3.0, 0.0));
		Mesh m = t.triangulate();

		Assert.assertEquals(3, m.countNodes());
		Assert.assertEquals(1, m.getSurfaceCount());

		int[] tri = m.getTriangleData(true)[0];
		Vector[] v = m.getVectors(true);
		Assert.assertEquals(2.0, v[tri[1]].getX(), 1e-6);
		Assert.assertEquals(3.0, v[tri[2]].getY(), 1e-6);
		Assert.assertEquals(t.getColor(), m.getColor());
	}

	/** {@link ModelData} returns a mesh format as a scene holding the one mesh. */
	@Test(timeout = 60000)
	public void decodeMeshAsScene() throws IOException {
		GtsResource gts = new GtsResource.MeshTranscoder().transcode(new MeshResource(square()));

		Scene<?> scene = ModelData.decodeScene(new ByteArrayInputStream(gts.getData()),
				ModelData.GTSEncoding, null);

		Assert.assertEquals(1, scene.size());
		ShadableSurface surface = scene.get(0);
		assertSquare((Mesh) surface);
	}
}
