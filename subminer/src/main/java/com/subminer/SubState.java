package com.subminer;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.world.PersistentState;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class SubState extends PersistentState {
    public int totalSubs = 0;
    public int dayStartSubs = 0;
    public long day = -1;
    public boolean initialized = false;
    public final Map<UUID, Integer> mined = new HashMap<>();

    @Override
    public NbtCompound writeNbt(NbtCompound nbt) {
        nbt.putInt("total", totalSubs);
        nbt.putInt("dayStart", dayStartSubs);
        nbt.putLong("day", day);
        nbt.putBoolean("init", initialized);
        NbtCompound m = new NbtCompound();
        mined.forEach((k, v) -> m.putInt(k.toString(), v));
        nbt.put("mined", m);
        return nbt;
    }

    public static SubState fromNbt(NbtCompound nbt) {
        SubState s = new SubState();
        s.totalSubs = nbt.getInt("total");
        s.dayStartSubs = nbt.getInt("dayStart");
        s.day = nbt.getLong("day");
        s.initialized = nbt.getBoolean("init");
        NbtCompound m = nbt.getCompound("mined");
        for (String k : m.getKeys()) s.mined.put(UUID.fromString(k), m.getInt(k));
        return s;
    }
}
