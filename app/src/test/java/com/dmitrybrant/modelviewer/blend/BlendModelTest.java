package com.dmitrybrant.modelviewer.blend;

import com.dmitrybrant.modelviewer.Material;
import com.dmitrybrant.modelviewer.MeshModel;
import com.dmitrybrant.modelviewer.MeshPart;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.*;

public class BlendModelTest {
    private static final String RAW_DIR = "src/test/res/raw/";
    private static final float TOLERANCE = 1e-3f;

    private static final int FACE_SMOOTH = 1;
    private static final int MODE_VERTEX_COLOR_PAINT = 1 << 7;
    private static final int OBJECT_MESH = 1;
    private static final int LAYER_MLOOPUV = 16;

    /** The expected values are those that are printed by Blender when making the file: see modifiers_blend.py. */
    @Test
    public void testModifiers() throws Exception {
        MeshModel model = load("modifiers.blend");
        check(model, "Subdivided", 192, 13.2227f, -0.9167f, -1.0000f, -0.9167f, 0.9167f, 0.8715f, 0.9167f);
        check(model, "Mirrored", 8, 4.0000f, 4.0000f, 0.0000f, -1.0000f, 6.0000f, 0.0000f, 1.0000f);
        check(model, "Solid", 12, 4.0000f, 10.0000f, -0.5000f, -1.0000f, 11.0000f, 0.0000f, 0.0000f);
        check(model, "Repeated", 6, 3.0000f, 15.0000f, 0.0000f, -4.0000f, 16.0000f, 0.0000f, 0.0000f);
        check(model, "Morphed", 2, 1.0000f, 20.0000f, 1.5000f, -1.0000f, 21.0000f, 1.5000f, 0.0000f);
        check(model, "Bent", 8, 4.0000f, 25.0000f, 0.0000f, 0.0000f, 26.0000f, 2.0000f, 2.0000f);
        check(model, "Child", 2, 4.0000f, 28.0000f, 0.0000f, -4.0000f, 30.0000f, 0.0000f, -2.0000f);
        check(model, "Textured", 2, 1.0000f, 40.0000f, 0.0000f, -1.0000f, 41.0000f, 0.0000f, 0.0000f);
        check(model, "Instanced", 12, 6.0000f, 34.5000f, -0.5000f, -0.5000f, 35.5000f, 0.5000f, 0.5000f);
        // Faces that are inside out are visible in Blender.
        assertTrue(model.isDoubleSided());
        // Objects that aren't rendered aren't shown.
        assertEquals(9, model.getParts().size());
    }

    @Test
    public void testNodeMaterials() throws Exception {
        MeshModel model = load("modifiers.blend");
        Material solid = part(model, "Solid").getMaterial();
        // Colors are linear in the file.
        assertArrayEquals(new float[]{1, 0.5f, 0}, solid.getDiffuseColor(), TOLERANCE);
        assertEquals(0.5f, solid.getOpacity(), TOLERANCE);
        assertEquals(Material.AlphaMode.BLEND, solid.getAlphaMode());
        assertNull(solid.getDiffuseTexture());

        MeshPart textured = part(model, "Textured");
        byte[] image = textured.getMaterial().getDiffuseTexture();
        assertArrayEquals(new byte[]{(byte) 0x89, 'P', 'N', 'G'}, Arrays.copyOf(image, 4));
        assertEquals(Material.AlphaMode.OPAQUE, textured.getMaterial().getAlphaMode());
        // Texture coordinates were made the same as the position within the quad.
        for (int i = textured.getFirst(); i < textured.getFirst() + textured.getCount(); i++) {
            int v = model.getIndexBuffer().get(i);
            assertEquals(model.getVertexBuffer().get(v * 3) - 40, model.getTexCoordBuffer().get(v * 2), TOLERANCE);
            assertEquals(-model.getVertexBuffer().get(v * 3 + 2), model.getTexCoordBuffer().get(v * 2 + 1), TOLERANCE);
        }
    }

    /** Vertices are shared by triangles, except where their normals are different. */
    @Test
    public void testSharedVertices() throws Exception {
        MeshModel plane = new BlendModel(new ByteArrayInputStream(oldFile(4, ByteOrder.LITTLE_ENDIAN)), null);
        assertEquals(5, plane.getVertexCount());
        assertEquals(9, plane.getIndexCount());

        MeshModel model = load("modifiers.blend");
        MeshPart cube = part(model, "Instanced");
        Set<Integer> vertices = new HashSet<>();
        for (int i = cube.getFirst(); i < cube.getFirst() + cube.getCount(); i++) {
            vertices.add(model.getIndexBuffer().get(i));
        }
        assertEquals(24, vertices.size());
    }

    /** Files from before 2.63 have faces with up to four vertices, and may be from any kind of computer. */
    @Test
    public void testOldFiles() throws Exception {
        for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            for (int pointerSize : new int[]{4, 8}) {
                MeshModel model = new BlendModel(new ByteArrayInputStream(oldFile(pointerSize, order)), null);
                // A quad and a triangle, without the face that's just an edge, or the object that's on a hidden layer.
                check(model, "Red", 3, 1.5f, 10, 5, -1, 11, 5, 1);
                Material material = model.getParts().get(0).getMaterial();
                assertArrayEquals(new float[]{0.4f, 0.1f, 0}, material.getDiffuseColor(), TOLERANCE);
                assertArrayEquals(new float[]{0.5f, 0.5f, 0.5f}, material.getSpecularColor(), TOLERANCE);
                assertEquals(50, material.getShininess(), TOLERANCE);
                for (int v = 0; v < model.getVertexCount(); v++) {
                    assertEquals(0.2f, model.getColorBuffer().get(v * 4), TOLERANCE);
                    assertEquals(0.4f, model.getColorBuffer().get(v * 4 + 1), TOLERANCE);
                    assertEquals(0.6f, model.getColorBuffer().get(v * 4 + 2), TOLERANCE);
                }
            }
        }
    }

    /** Files from 2.63 to 3.x have polygons with any number of corners. This one has an L-shaped one, which is mirrored by its object. */
    @Test
    public void testPolygons() throws Exception {
        byte[] data = polygonFile(false);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(data);
        }
        for (byte[] file : new byte[][]{data, compressed.toByteArray()}) {
            MeshModel model = new BlendModel(new ByteArrayInputStream(file), null);
            check(model, null, 4, 3, -2, 0, -2, 0, 0, 0);
            // The mesh faces up, and still does when it's mirrored.
            assertEquals(1, model.getNormalBuffer().get(1), TOLERANCE);
            assertFalse(model.getHasMaterials());
        }
    }

    @Test
    public void testInvalidFiles() throws Exception {
        assertThrows(IOException.class, () -> new BlendModel(new ByteArrayInputStream("solid but not a Blender file".getBytes()), null));
        assertThrows(IOException.class, () -> new BlendModel(new ByteArrayInputStream(new byte[0]), null));
        // Faces that have vertices that don't exist.
        assertThrows(IOException.class, () -> new BlendModel(new ByteArrayInputStream(polygonFile(true)), null));

        byte[] data = oldFile(4, ByteOrder.LITTLE_ENDIAN);
        for (int length = 0; length < data.length; length += 50) {
            byte[] truncated = Arrays.copyOf(data, length);
            assertThrows(IOException.class, () -> new BlendModel(new ByteArrayInputStream(truncated), null));
        }
        byte[] compressed = Files.readAllBytes(Paths.get(RAW_DIR + "modifiers.blend"));
        assertThrows(IOException.class, () -> new BlendModel(new ByteArrayInputStream(Arrays.copyOf(compressed, compressed.length / 2)), null));
    }

    private static MeshModel load(String name) throws IOException {
        try (InputStream stream = new FileInputStream(RAW_DIR + name)) {
            return new BlendModel(stream, null);
        }
    }

    private static MeshPart part(MeshModel model, String materialName) {
        for (MeshPart part : model.getParts()) {
            if (part.getMaterial().getName().equals(materialName)) {
                return part;
            }
        }
        throw new AssertionError("No part with material " + materialName);
    }

    /**
     * Checks the number of triangles, their total area, and the bounds (minimum and maximum) of what has a material, or of the whole
     * model if it's null, and that triangles face the same way as their normals.
     */
    private static void check(MeshModel model, String materialName, int triangleCount, float area, float... bounds) {
        int first = 0;
        int count = model.getIndexCount();
        if (materialName != null) {
            first = part(model, materialName).getFirst();
            count = part(model, materialName).getCount();
        }
        assertEquals(materialName, triangleCount * 3, count);
        FloatBuffer positions = model.getVertexBuffer();
        FloatBuffer normals = model.getNormalBuffer();
        double totalArea = 0;
        float[] actual = new float[6];
        Arrays.fill(actual, 0, 3, Float.MAX_VALUE);
        Arrays.fill(actual, 3, 6, -Float.MAX_VALUE);
        for (int i = first; i < first + count; i += 3) {
            float[][] p = new float[3][3];
            for (int k = 0; k < 9; k++) {
                p[k / 3][k % 3] = positions.get(model.getIndexBuffer().get(i + k / 3) * 3 + k % 3);
                actual[k % 3] = Math.min(actual[k % 3], p[k / 3][k % 3]);
                actual[k % 3 + 3] = Math.max(actual[k % 3 + 3], p[k / 3][k % 3]);
            }
            double[] cross = new double[3];
            for (int k = 0; k < 3; k++) {
                int k1 = (k + 1) % 3;
                int k2 = (k + 2) % 3;
                cross[k] = (p[1][k1] - p[0][k1]) * (p[2][k2] - p[0][k2]) - (p[1][k2] - p[0][k2]) * (p[2][k1] - p[0][k1]);
            }
            totalArea += Math.sqrt(cross[0] * cross[0] + cross[1] * cross[1] + cross[2] * cross[2]) / 2;
            for (int corner = 0; corner < 3; corner++) {
                int v = model.getIndexBuffer().get(i + corner) * 3;
                float x = normals.get(v);
                float y = normals.get(v + 1);
                float z = normals.get(v + 2);
                assertEquals(1, Math.sqrt(x * x + y * y + z * z), TOLERANCE);
                assertTrue(materialName, x * cross[0] + y * cross[1] + z * cross[2] > 0);
            }
        }
        assertEquals(materialName, area, totalArea, area * TOLERANCE);
        assertArrayEquals(materialName, bounds, actual, TOLERANCE);
    }

    private static void defineScene(BlendTestWriter writer, String... meshFields) {
        writer.define("FileGlobal", "void *curscene");
        writer.define("Scene", "ID id", "ListBase base", "int lay");
        writer.define("Base", "void *next", "void *prev", "int lay", "void *object");
        writer.define("Object", "ID id", "short type", "short partype", "int lay", "void *data", "void **mat", "float obmat[4][4]");
        writer.define("Material", "ID id", "float r", "float g", "float b", "float specr", "float specg", "float specb",
                "float spec", "float ref", "float alpha", "float emit", "short har", "short pad", "int mode");
        writer.define("Mesh", meshFields);
    }

    private static double[] transform(double scaleX, double x, double y, double z) {
        return new double[]{scaleX, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, x, y, z, 1};
    }

    /** A file with a quad and a triangle next to it, which are in another object that's hidden, too. */
    private static byte[] oldFile(int pointerSize, ByteOrder order) {
        BlendTestWriter writer = new BlendTestWriter(240, pointerSize, order);
        defineScene(writer, "ID id", "void *mvert", "void *mface", "void *mcol", "void **mat", "int totvert", "int totface");
        writer.define("MVert", "float co[3]", "short no[3]", "char flag", "char mat_nr");
        writer.define("MFace", "int v1", "int v2", "int v3", "int v4", "char mat_nr", "char edcode", "char flag", "char pad");
        writer.define("MCol", "char a", "char r", "char g", "char b");
        int scene = writer.newAddress();
        int[] bases = {writer.newAddress(), writer.newAddress()};
        int[] objects = {writer.newAddress(), writer.newAddress()};
        int mesh = writer.newAddress();
        int material = writer.newAddress();
        writer.add("GLOB", writer.newAddress(), "FileGlobal", writer.struct("FileGlobal", "curscene", scene));
        writer.add("SC", scene, "Scene", writer.struct("Scene", "id.name", "SCScene", "base.first", bases[0], "base.last", bases[1], "lay", 1));
        writer.add("DATA", bases[0], "Base", writer.struct("Base", "next", bases[1], "lay", 1, "object", objects[0]));
        writer.add("DATA", bases[1], "Base", writer.struct("Base", "prev", bases[0], "lay", 2, "object", objects[1]));
        for (int i = 0; i < 2; i++) {
            writer.add("OB", objects[i], "Object", writer.struct("Object", "id.name", "OBObject" + i, "type", OBJECT_MESH, "lay", i + 1,
                    "data", mesh, "obmat", transform(1, 10, 0, 5)));
        }
        writer.add("MA", material, "Material", writer.struct("Material", "id.name", "MARed", "r", 0.5, "g", 0.125, "ref", 0.8, "alpha", 1,
                "specr", 1, "specg", 1, "specb", 1, "spec", 0.5, "har", 50, "mode", MODE_VERTEX_COLOR_PAINT));
        int vertices = writer.newAddress();
        int faces = writer.newAddress();
        int colors = writer.newAddress();
        int materials = writer.newAddress();
        writer.add("ME", mesh, "Mesh", writer.struct("Mesh", "id.name", "MEMesh", "mvert", vertices, "mface", faces, "mcol", colors,
                "mat", materials, "totvert", 5, "totface", 3));
        writer.add("DATA", materials, null, writer.pointers(material));
        double[][] positions = {{0, 0, 0}, {1, 0, 0}, {1, 1, 0}, {0, 1, 0}, {1, -1, 0}};
        writer.add("DATA", vertices, "MVert", Arrays.stream(positions).map(p -> writer.struct("MVert", "co", p)).toArray(byte[][]::new));
        writer.add("DATA", faces, "MFace",
                writer.struct("MFace", "v1", 0, "v2", 1, "v3", 2, "v4", 3, "flag", FACE_SMOOTH),
                writer.struct("MFace", "v1", 1, "v2", 4),
                writer.struct("MFace", "v1", 1, "v2", 0, "v3", 4));
        // The names of red and blue are the wrong way around.
        writer.add("DATA", colors, "MCol", Collections.nCopies(12, writer.struct("MCol", "a", 255, "b", 51, "g", 102, "r", 153)).toArray(new byte[0][]));
        return writer.toByteArray();
    }

    /** A file with an L-shaped polygon. */
    private static byte[] polygonFile(boolean isDamaged) {
        BlendTestWriter writer = new BlendTestWriter(279, 8, ByteOrder.LITTLE_ENDIAN);
        writer.define("CustomDataLayer", "int type", "int active_rnd", "char name[64]", "void *data");
        writer.define("CustomData", "void *layers", "int totlayer");
        defineScene(writer, "ID id", "void *mvert", "void *mpoly", "void *mloop", "int totvert", "int totpoly", "int totloop", "CustomData ldata");
        writer.define("MVert", "float co[3]", "short no[3]", "char flag", "char bweight");
        writer.define("MPoly", "int loopstart", "int totloop", "short mat_nr", "char flag", "char pad");
        writer.define("MLoop", "int v", "int e");
        writer.define("MLoopUV", "float uv[2]", "int flag");
        int scene = writer.newAddress();
        int base = writer.newAddress();
        int object = writer.newAddress();
        int mesh = writer.newAddress();
        writer.add("SC", scene, "Scene", writer.struct("Scene", "id.name", "SCScene", "base.first", base, "base.last", base, "lay", 1));
        writer.add("DATA", base, "Base", writer.struct("Base", "lay", 1, "object", object));
        writer.add("OB", object, "Object", writer.struct("Object", "id.name", "OBObject", "type", OBJECT_MESH, "lay", 1, "data", mesh,
                "obmat", transform(-1, 0, 0, 0)));
        int vertices = writer.newAddress();
        int polygons = writer.newAddress();
        int corners = writer.newAddress();
        int layers = writer.newAddress();
        int uvs = writer.newAddress();
        writer.add("ME", mesh, "Mesh", writer.struct("Mesh", "id.name", "MEMesh", "mvert", vertices, "mpoly", polygons, "mloop", corners,
                "totvert", 6, "totpoly", 1, "totloop", 6, "ldata.layers", layers, "ldata.totlayer", 1));
        double[][] positions = {{0, 0, 0}, {2, 0, 0}, {2, 1, 0}, {1, 1, 0}, {1, 2, 0}, {0, 2, 0}};
        writer.add("DATA", vertices, "MVert", Arrays.stream(positions).map(p -> writer.struct("MVert", "co", p)).toArray(byte[][]::new));
        writer.add("DATA", polygons, "MPoly", writer.struct("MPoly", "totloop", 6));
        byte[][] loops = new byte[6][];
        for (int i = 0; i < 6; i++) {
            loops[i] = writer.struct("MLoop", "v", isDamaged && i == 3 ? 100 : i);
        }
        writer.add("DATA", corners, "MLoop", loops);
        writer.add("DATA", layers, "CustomDataLayer", writer.struct("CustomDataLayer", "type", LAYER_MLOOPUV, "name", "UVMap", "data", uvs));
        writer.add("DATA", uvs, "MLoopUV", Collections.nCopies(6, writer.struct("MLoopUV")).toArray(new byte[0][]));
        return writer.toByteArray();
    }
}
