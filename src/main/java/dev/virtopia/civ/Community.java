package dev.virtopia.civ;

import com.google.gson.Gson;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Per-dimension knowledge. Hearsay preserves the original observation time. */
final class Community extends SavedData {
    static final long EXPIRY = 7 * 24000L;
    private static final Gson JSON = new Gson();
    private static final Factory<Community> FACTORY = new Factory<>(Community::new, Community::load, null);
    final Map<UUID, Mind> minds = new LinkedHashMap<>();
    final List<Note> notes = new ArrayList<>();

    static Community get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(FACTORY, "virtopia_civ");
    }

    Mind mind(Villager v) {
        setDirty();
        return minds.computeIfAbsent(v.getUUID(), id -> new Mind());
    }

    record Fact(String kind, long location, long observed, boolean present) {
        BlockPos pos() { return BlockPos.of(location); }
        String key() { return kind + "/" + location; }

        String words() {
            BlockPos p = pos();
            return (present ? "I saw " : "I no longer see ") + kind + " at " + p.toShortString() + ".";
        }
    }

    record Note(UUID author, long location, Fact fact) {}
    record Contact(float trust, int encounters, long lastSeen) {}

    static final class Mind {
        float hunger = 0.2f;
        final Map<UUID, Contact> contacts = new LinkedHashMap<>();
        final Map<String, Fact> facts = new LinkedHashMap<>();
        long heardUntil, alarmUntil, messageUntil, speakAfter, writeAfter;
        String sound = "";
        String goal = "explore";
        long goalUntil;
        long lastSeen;

        void meet(Entity who, long now, float change) {
            var old = contacts.remove(who.getUUID());
            float trust = old == null ? 0.5f : old.trust;
            contacts.put(who.getUUID(), new Contact(Math.clamp(trust + change, 0, 1),
                    old == null ? 1 : old.encounters + 1, now));
            if (contacts.size() > 64) contacts.remove(contacts.keySet().iterator().next());
        }

        float trust(Entity who) {
            var contact = who == null ? null : contacts.get(who.getUUID());
            return contact == null ? 0.5f : contact.trust;
        }

        boolean knows(String kind) {
            return facts.values().stream().anyMatch(f -> f.present && f.kind.equals(kind));
        }

        boolean newToMe(Fact f) {
            Fact old = facts.get(f.key());
            return old == null || (old.observed < f.observed && old.present != f.present);
        }

        void learn(Fact f) {
            var old = facts.get(f.key());
            if (old != null && old.observed >= f.observed) return;
            facts.remove(f.key());
            facts.put(f.key(), f);
            if (facts.size() > 48) facts.remove(facts.keySet().iterator().next());
        }

        void observe(Skills skills, long now) {
            lastSeen = now;
            facts.values().removeIf(f -> now - f.observed > EXPIRY);
            for (var fact : List.copyOf(facts.values())) {
                if (fact.present && !skills.stillValid(fact.kind, fact.pos()))
                    learn(new Fact(fact.kind, fact.location, now, false));
            }
            skills.sightings().forEach((kind, pos) -> {
                if (!List.of("animal", "threat", "villager", "shelter").contains(kind))
                    learn(new Fact(kind, pos.asLong(), now, true));
            });
        }

        Fact tell(Mind recipient) {
            return facts.values().stream().filter(f -> recipient == null || recipient.newToMe(f))
                    .max(Comparator.comparingLong(Fact::observed)).orElse(null);
        }
    }

    Note unread(Villager v, Mind mind, long now) {
        return notes.stream().filter(n -> !n.author.equals(v.getUUID())
                && now - n.fact.observed <= EXPIRY && v.blockPosition().closerThan(BlockPos.of(n.location), 6)
                && mind.newToMe(n.fact)).max(Comparator.comparingLong(n -> n.fact.observed)).orElse(null);
    }

    boolean write(UUID author, BlockPos pos, Fact fact) {
        if (fact == null) return false;
        for (var note : notes.reversed()) {
            if (!note.fact.key().equals(fact.key()) || !BlockPos.of(note.location).closerThan(pos, 6))
                continue;
            if (note.fact.observed >= fact.observed || (note.fact.present == fact.present
                    && fact.observed - note.fact.observed < EXPIRY)) return false;
            break;
        }
        notes.removeIf(n -> n.fact.key().equals(fact.key()) && BlockPos.of(n.location).closerThan(pos, 6));
        notes.add(new Note(author, pos.asLong(), fact));
        if (notes.size() > 256) notes.removeFirst();
        setDirty();
        return true;
    }

    void prune(long now) {
        if (minds.values().removeIf(m -> now - m.lastSeen > 30 * 24000L)) setDirty();
        if (notes.removeIf(n -> now - n.fact.observed > EXPIRY)) setDirty();
    }

    @Override public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        var agents = new CompoundTag();
        minds.forEach((id, mind) -> agents.putString(id.toString(), JSON.toJson(mind)));
        tag.put("minds", agents);
        var board = new ListTag();
        for (var note : notes) board.add(net.minecraft.nbt.StringTag.valueOf(JSON.toJson(note)));
        tag.put("notes", board);
        return tag;
    }

    static Community load(CompoundTag tag, HolderLookup.Provider registries) {
        var state = new Community();
        var agents = tag.getCompound("minds");
        for (String id : agents.getAllKeys())
            state.minds.put(UUID.fromString(id), JSON.fromJson(agents.getString(id), Mind.class));
        for (var item : tag.getList("notes", Tag.TAG_STRING))
            state.notes.add(JSON.fromJson(item.getAsString(), Note.class));
        return state;
    }
}
