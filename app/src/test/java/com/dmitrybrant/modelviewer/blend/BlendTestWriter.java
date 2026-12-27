package com.dmitrybrant.modelviewer.blend;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes small Blender files for testing, with structs that have only the fields that are defined
 * by the test, in the format that was used before Blender 5.0, by computers of any kind.
 */
class BlendTestWriter {
    private static final Pattern FIELD = Pattern.compile("(\\w+) (\\**)(\\w+)((?:\\[\\d+])*)");

    private static class Field {
        final String type;
        final String fullName;
        final boolean isPointer;
        int length = 1;

        Field(String type, String fullName, boolean isPointer) {
            this.type = type;
            this.fullName = fullName;
            this.isPointer = isPointer;
        }
    }

    private final int version;
    private final int pointerSize;
    private final ByteOrder order;
    private final Map<String, Integer> typeSizes = new LinkedHashMap<>();
    private final Map<String, Map<String, Field>> structs = new LinkedHashMap<>();
    private final ByteArrayOutputStream blocks = new ByteArrayOutputStream();
    private int nextAddress = 0x1000;

    BlendTestWriter(int version, int pointerSize, ByteOrder order) {
        this.version = version;
        this.pointerSize = pointerSize;
        this.order = order;
        typeSizes.put("char", 1);
        typeSizes.put("short", 2);
        typeSizes.put("int", 4);
        typeSizes.put("float", 4);
        typeSizes.put("void", 0);
        define("ID", "void *next", "void *prev", "char name[24]");
        define("ListBase", "void *first", "void *last");
    }

    /** Defines a struct with fields such as "float co[3]" or "void *next". Structs inside of it must be defined already. */
    void define(String name, String... fields) {
        Map<String, Field> map = new LinkedHashMap<>();
        int size = 0;
        for (String text : fields) {
            Matcher matcher = FIELD.matcher(text);
            if (!matcher.matches()) {
                throw new IllegalArgumentException(text);
            }
            Field field = new Field(matcher.group(1), text.substring(text.indexOf(' ') + 1), !matcher.group(2).isEmpty());
            for (String length : matcher.group(4).split("[\\[\\]]+")) {
                field.length *= length.isEmpty() ? 1 : Integer.parseInt(length);
            }
            map.put(matcher.group(3), field);
            size += size(field);
        }
        structs.put(name, map);
        typeSizes.put(name, size);
    }

    private int size(Field field) {
        return (field.isPointer ? pointerSize : typeSizes.get(field.type)) * field.length;
    }

    int newAddress() {
        return nextAddress += 0x100;
    }

    /**
     * Encodes a struct, given pairs of names and values, which may be numbers, arrays of numbers, or text.
     * Fields of structs inside of the struct have names such as "id.name".
     */
    byte[] struct(String type, Object... values) {
        ByteBuffer buffer = ByteBuffer.allocate(typeSizes.get(type)).order(order);
        for (int i = 0; i < values.length; i += 2) {
            write(buffer, 0, type, (String) values[i], values[i + 1]);
        }
        return buffer.array();
    }

    private void write(ByteBuffer buffer, int offset, String type, String path, Object value) {
        String[] parts = path.split("\\.", 2);
        for (Map.Entry<String, Field> entry : structs.get(type).entrySet()) {
            Field field = entry.getValue();
            if (!entry.getKey().equals(parts[0])) {
                offset += size(field);
                continue;
            }
            if (parts.length > 1) {
                write(buffer, offset, field.type, parts[1], value);
                return;
            }
            if (value instanceof String) {
                buffer.position(offset);
                buffer.put(((String) value).getBytes(StandardCharsets.UTF_8));
                return;
            }
            double[] numbers = value instanceof double[] ? (double[]) value : new double[]{((Number) value).doubleValue()};
            buffer.position(offset);
            for (double number : numbers) {
                if (field.isPointer && pointerSize == 8) {
                    buffer.putLong((long) number);
                } else if (field.isPointer || field.type.equals("int")) {
                    buffer.putInt((int) number);
                } else if (field.type.equals("float")) {
                    buffer.putFloat((float) number);
                } else if (field.type.equals("short")) {
                    buffer.putShort((short) number);
                } else {
                    buffer.put((byte) number);
                }
            }
            return;
        }
        throw new IllegalArgumentException("No field " + path + " in " + type);
    }

    byte[] pointers(int... addresses) {
        ByteBuffer buffer = ByteBuffer.allocate(addresses.length * pointerSize).order(order);
        for (int address : addresses) {
            if (pointerSize == 8) buffer.putLong(address); else buffer.putInt(address);
        }
        return buffer.array();
    }

    /** Adds a block with an array of structs. Blocks of data belong to the last block before them that has another code. */
    void add(String code, int address, String type, byte[]... items) {
        int length = 0;
        for (byte[] item : items) {
            length += item.length;
        }
        ByteBuffer data = ByteBuffer.allocate(length);
        for (byte[] item : items) {
            data.put(item);
        }
        addBlock(blocks, code, address, type == null ? 0 : new ArrayList<>(structs.keySet()).indexOf(type), items.length, data.array());
    }

    private void addBlock(ByteArrayOutputStream out, String code, int address, int structIndex, int count, byte[] data) {
        ByteBuffer header = ByteBuffer.allocate(16 + pointerSize).order(order);
        // Codes are numbers, so those of two letters start with zeros if the most significant byte is first.
        header.position(order == ByteOrder.BIG_ENDIAN ? 4 - code.length() : 0);
        header.put(code.getBytes(StandardCharsets.US_ASCII));
        header.position(4);
        header.putInt(data.length);
        if (pointerSize == 8) header.putLong(address); else header.putInt(address);
        header.putInt(structIndex);
        header.putInt(count);
        out.write(header.array(), 0, header.capacity());
        out.write(data, 0, data.length);
    }

    byte[] toByteArray() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String header = "BLENDER" + (pointerSize == 8 ? '-' : '_') + (order == ByteOrder.BIG_ENDIAN ? 'V' : 'v') + version;
        out.write(header.getBytes(StandardCharsets.US_ASCII), 0, 12);
        byte[] data = blocks.toByteArray();
        out.write(data, 0, data.length);
        addBlock(out, "DNA1", 0, 0, 1, dna());
        // Old files don't have the rest of the last block's header.
        out.write("ENDB".getBytes(StandardCharsets.US_ASCII), 0, 4);
        return out.toByteArray();
    }

    private byte[] dna() {
        List<String> names = new ArrayList<>();
        List<String> types = new ArrayList<>(typeSizes.keySet());
        for (Map<String, Field> fields : structs.values()) {
            for (Field field : fields.values()) {
                if (!names.contains(field.fullName)) {
                    names.add(field.fullName);
                }
            }
        }
        ByteBuffer buffer = ByteBuffer.allocate(0x10000).order(order);
        buffer.put("SDNA".getBytes(StandardCharsets.US_ASCII));
        putStrings(buffer, "NAME", names);
        putStrings(buffer, "TYPE", types);
        putTag(buffer, "TLEN");
        for (int size : typeSizes.values()) {
            buffer.putShort((short) size);
        }
        putTag(buffer, "STRC");
        buffer.putInt(structs.size());
        for (Map.Entry<String, Map<String, Field>> entry : structs.entrySet()) {
            buffer.putShort((short) types.indexOf(entry.getKey()));
            buffer.putShort((short) entry.getValue().size());
            for (Field field : entry.getValue().values()) {
                buffer.putShort((short) types.indexOf(field.type));
                buffer.putShort((short) names.indexOf(field.fullName));
            }
        }
        byte[] result = new byte[buffer.position()];
        buffer.flip();
        buffer.get(result);
        return result;
    }

    private static void putStrings(ByteBuffer buffer, String tag, List<String> strings) {
        putTag(buffer, tag);
        buffer.putInt(strings.size());
        for (String string : strings) {
            buffer.put(string.getBytes(StandardCharsets.US_ASCII));
            buffer.put((byte) 0);
        }
    }

    private static void putTag(ByteBuffer buffer, String tag) {
        buffer.position((buffer.position() + 3) & ~3);
        buffer.put(tag.getBytes(StandardCharsets.US_ASCII));
    }
}
