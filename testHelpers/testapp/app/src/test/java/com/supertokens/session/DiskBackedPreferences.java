package com.supertokens.session;

import android.content.SharedPreferences;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Models the platform contract: apply() only reaches memory until a later write is flushed, commit() reaches disk. */
class DiskBackedPreferences implements SharedPreferences {
    private Map<String, Object> memory;
    private Map<String, Object> disk;
    boolean failCommits;

    DiskBackedPreferences(Map<String, ?> stored) {
        memory = new HashMap<>(stored);
        disk = new HashMap<>(stored);
    }

    synchronized Map<String, Object> onDisk() { return new HashMap<>(disk); }

    @Override public synchronized Map<String, ?> getAll() { return new HashMap<>(memory); }
    @Override public synchronized boolean contains(String key) { return memory.containsKey(key); }
    @Override public synchronized String getString(String key, String fallback) {
        return memory.containsKey(key) ? (String) memory.get(key) : fallback;
    }
    @Override public Set<String> getStringSet(String key, Set<String> fallback) { throw new UnsupportedOperationException(); }
    @Override public int getInt(String key, int fallback) { throw new UnsupportedOperationException(); }
    @Override public long getLong(String key, long fallback) { throw new UnsupportedOperationException(); }
    @Override public float getFloat(String key, float fallback) { throw new UnsupportedOperationException(); }
    @Override public boolean getBoolean(String key, boolean fallback) { throw new UnsupportedOperationException(); }
    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { }
    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { }

    @Override public Editor edit() {
        final Map<String, Object> changes = new HashMap<>();
        return new Editor() {
            @Override public Editor putString(String key, String value) { changes.put(key, value); return this; }
            @Override public Editor remove(String key) { changes.put(key, null); return this; }
            @Override public Editor putStringSet(String key, Set<String> value) { throw new UnsupportedOperationException(); }
            @Override public Editor putInt(String key, int value) { throw new UnsupportedOperationException(); }
            @Override public Editor putLong(String key, long value) { throw new UnsupportedOperationException(); }
            @Override public Editor putFloat(String key, float value) { throw new UnsupportedOperationException(); }
            @Override public Editor putBoolean(String key, boolean value) { throw new UnsupportedOperationException(); }
            @Override public Editor clear() { throw new UnsupportedOperationException(); }

            @Override public void apply() {
                synchronized (DiskBackedPreferences.this) {
                    for (Map.Entry<String, Object> change : changes.entrySet()) {
                        if (change.getValue() == null) memory.remove(change.getKey());
                        else memory.put(change.getKey(), change.getValue());
                    }
                }
            }

            @Override public boolean commit() {
                synchronized (DiskBackedPreferences.this) {
                    apply();
                    if (failCommits) return false;
                    disk = new HashMap<>(memory);
                    return true;
                }
            }
        };
    }
}
