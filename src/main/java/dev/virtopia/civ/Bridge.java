package dev.virtopia.civ;

import com.google.gson.Gson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One in-flight batch. The worker only receives snapshots, never Minecraft objects. */
final class Bridge implements AutoCloseable {
    static final List<String> ACTIONS = List.of(
            "idle", "explore", "forage", "mine", "craft", "build", "farm", "feed", "defend",
            "eat", "rest", "barter", "equip", "breed", "talk", "write", "read", "travel");
    static final List<String> FEATURES = List.of(
            "health", "hunger", "food", "materials", "gear", "shelter", "night", "threat",
            "peer", "player", "trust", "heard", "alarm", "message", "unread", "knowledge",
            "ore", "cave", "tree", "bed", "bell", "farm", "water", "stone", "animal",
            "food_source", "knows_ore", "knows_bed", "knows_farm", "builder", "grower", "social");

    record Row(int id, float[] obs, boolean[] mask, long ack, float reward, boolean done, boolean success) {}
    record Request(int version, String session, long seq, List<String> actions, List<String> features,
                   List<Row> rows) {}
    record Choice(int id, String action) {}
    record Reply(int version, long seq, List<Choice> choices) {}

    private static final Gson JSON = new Gson();
    private static final Logger LOG = LoggerFactory.getLogger(Bridge.class);
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("civ-policy").factory());
    private final int port;
    private long warnAfter;

    Bridge(int port) {
        this.port = port;
    }

    CompletableFuture<List<Choice>> decide(String session, long seq, List<Row> rows) {
        var request = new Request(1, session, seq, ACTIONS, FEATURES, List.copyOf(rows));
        return CompletableFuture.supplyAsync(() -> exchange(request), worker);
    }

    private List<Choice> exchange(Request request) {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 200);
            socket.setSoTimeout(2000);
            socket.getOutputStream().write((JSON.toJson(request) + "\n").getBytes(StandardCharsets.UTF_8));
            // Service closes the connection after one reply. Bound length and total read time.
            long deadline = System.nanoTime() + 2_000_000_000L;
            byte[] data = new byte[32768];
            int len = 0;
            while (len < data.length && System.nanoTime() < deadline) {
                int n = socket.getInputStream().read(data, len, data.length - len);
                if (n == -1) throw new EOFException("Incomplete reply");
                len += n;
                if (data[len - 1] != '\n') continue;
                var reply = JSON.fromJson(new String(data, 0, len, StandardCharsets.UTF_8), Reply.class);
                if (reply.version != 1 || reply.seq != request.seq || reply.choices.size() > request.rows.size())
                    throw new IOException("Wrong reply schema, sequence or length");
                return new ArrayList<>(reply.choices);
            }
            throw new IOException("Oversized or late reply");
        } catch (IOException | RuntimeException e) {
            if (System.currentTimeMillis() > warnAfter) {
                LOG.warn("Civ policy unavailable, using local goals ({})", e.toString());
                warnAfter = System.currentTimeMillis() + 30000;
            }
            return List.of();
        }
    }

    @Override public void close() {
        worker.shutdownNow();
    }
}
