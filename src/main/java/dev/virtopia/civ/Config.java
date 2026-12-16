package dev.virtopia.civ;

import net.minecraft.world.level.ChunkPos;

record Config(boolean enabled, boolean edits, int port, int interval, int limit, ChunkPos anchor, int radius,
              boolean crops) {
    static Config read() {
        var anchor = System.getenv("CIV_ANCHOR");
        ChunkPos center = null;
        if (anchor != null && !anchor.isBlank()) {
            String[] pair = anchor.split(",", -1);
            if (pair.length != 2) throw new IllegalArgumentException("Expected CIV_ANCHOR=x,z in chunks");
            center = new ChunkPos(Integer.parseInt(pair[0].trim()), Integer.parseInt(pair[1].trim()));
            if (Math.abs((long) center.x) > 1874900 || Math.abs((long) center.z) > 1874900)
                throw new IllegalArgumentException("CIV_ANCHOR outside world");
        }
        return new Config(Boolean.parseBoolean(System.getenv("CIV_ENABLED")),
                Boolean.parseBoolean(System.getenv("CIV_EDITS")), number("CIV_PORT", 0, 0, 65535),
                number("CIV_INTERVAL", 20, 5, 1200), number("CIV_MAX_AGENTS", 32, 1, 256),
                center, number("CIV_RADIUS", 2, 0, 8), Boolean.parseBoolean(System.getenv("CIV_CROPS")));
    }

    private static int number(String key, int fallback, int low, int high) {
        String text = System.getenv(key);
        int value = text == null ? fallback : Integer.parseInt(text.trim());
        if (value < low || value > high)
            throw new IllegalArgumentException(key + " outside [" + low + ", " + high + "]");
        return value;
    }
}
