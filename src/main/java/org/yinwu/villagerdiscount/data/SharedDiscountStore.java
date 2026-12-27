package org.yinwu.villagerdiscount.data;

import net.yinwu.lib.scheduler.SchedulerUtil;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.yinwu.villagerdiscount.YinwuVillagerDiscountPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 每只村民的共享折扣记录。区域线程只读写不可变条目，保存时在短锁内拍快照。
 * 文件读写共用 ioLock，序列化和磁盘操作期间允许区域线程继续更新记录。
 */
public class SharedDiscountStore {

    // shared / applied 是 MAJOR_POSITIVE 原始值，minor 是 MINOR_POSITIVE 原始值。
    public record Entry(int shared, int applied, int minor, int cures, long lastSeen) {}

    private final YinwuVillagerDiscountPlugin plugin;
    private final File file;
    private final Object ioLock = new Object();
    private boolean writable;
    // 以下两个集合只在 synchronized (this) 内访问。dirty 中不存在于 entries 的 ID 表示待删除。
    private Map<UUID, Entry> entries = new HashMap<>();
    private Set<UUID> dirty = new HashSet<>();
    private Object saveTask;

    public SharedDiscountStore(YinwuVillagerDiscountPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "data.yml");
    }

    public synchronized void put(UUID villagerId, Entry entry) {
        entries.put(villagerId, entry);
        dirty.add(villagerId);
    }

    public synchronized Entry peek(UUID villagerId) {
        return entries.get(villagerId);
    }

    public synchronized Integer sharedValue(UUID villagerId) {
        Entry entry = entries.get(villagerId);
        return entry == null ? null : entry.shared();
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized int totalShared() {
        int sum = 0;
        for (Entry entry : entries.values()) {
            sum += entry.shared();
        }
        return sum;
    }

    /**
     * 先完整解析再切换。重载时保留本地尚未落盘的治愈、接管和清理操作，
     * 其余村民仍接受管理员对 data.yml 的修改。解析失败时禁止覆盖原文件。
     */
    public boolean load() {
        synchronized (ioLock) {
            try {
                if (Files.notExists(file.toPath())) {
                    // 首次启动还没有文件；运行中暂时移走文件也不应清空内存。
                    writable = true;
                    return true;
                }
                Map<UUID, Entry> loaded = readEntries();
                synchronized (this) {
                    for (UUID id : dirty) {
                        Entry current = entries.get(id);
                        if (current == null) {
                            loaded.remove(id);
                        } else {
                            loaded.put(id, current);
                        }
                    }
                    entries = loaded;
                }
                writable = true;
                plugin.getLogger().info("已载入 " + size() + " 条村民折扣记录");
                return true;
            } catch (IOException | InvalidConfigurationException | IllegalArgumentException ex) {
                writable = false;
                plugin.getLogger().warning("读取 data.yml 失败，保留内存记录并暂停写盘，请修复后重载: " + ex.getMessage());
                return false;
            }
        }
    }

    private Map<UUID, Entry> readEntries() throws IOException, InvalidConfigurationException {
        YamlConfiguration yml = new YamlConfiguration();
        yml.load(file);
        Map<UUID, Entry> loaded = new HashMap<>();
        ConfigurationSection section = yml.getConfigurationSection("villagers");
        if (section == null) {
            // 旧版空表只有 version 字段。
            if (!yml.contains("villagers") && yml.getInt("version") == 1) {
                return loaded;
            }
            throw new InvalidConfigurationException("villagers 不是有效的数据段");
        }
        for (String key : section.getKeys(false)) {
            UUID id = UUID.fromString(key);
            ConfigurationSection row = section.getConfigurationSection(key);
            if (row == null || !row.isInt("shared")) {
                throw new InvalidConfigurationException("村民记录格式错误: " + key);
            }
            int shared = row.getInt("shared");
            // 兼容早期没有 minor 的记录；显式保存的 0 需要原样保留。
            int minor = row.getInt("minor", shared > 0 ? 25 : 0);
            loaded.put(id, new Entry(shared, row.getInt("applied", shared), minor,
                    row.getInt("cures", 0), row.getLong("last-seen", System.currentTimeMillis())));
        }
        return loaded;
    }

    public boolean saveNow() {
        synchronized (ioLock) {
            if (!writable) {
                return false;
            }
            Map<UUID, Entry> snapshot;
            Set<UUID> saving;
            synchronized (this) {
                if (dirty.isEmpty()) {
                    return true;
                }
                snapshot = new HashMap<>(entries);
                saving = dirty;
                dirty = new HashSet<>();
            }
            try {
                writeSnapshot(snapshot);
                return true;
            } catch (IOException | RuntimeException ex) {
                synchronized (this) {
                    dirty.addAll(saving);
                }
                plugin.getLogger().warning("保存 data.yml 失败，已保留待写记录: " + ex.getMessage());
                return false;
            }
        }
    }

    void writeSnapshot(Map<UUID, Entry> snapshot) throws IOException {
        YamlConfiguration yml = new YamlConfiguration();
        yml.set("version", 1);
        ConfigurationSection villagers = yml.createSection("villagers");
        for (Map.Entry<UUID, Entry> pair : snapshot.entrySet()) {
            ConfigurationSection row = villagers.createSection(pair.getKey().toString());
            Entry entry = pair.getValue();
            row.set("shared", entry.shared());
            row.set("applied", entry.applied());
            row.set("minor", entry.minor());
            row.set("cures", entry.cures());
            row.set("last-seen", entry.lastSeen());
        }
        Path target = file.toPath();
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "data-", ".tmp");
        try {
            yml.save(temporary.toFile());
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public void startAutoSave(int intervalSeconds) {
        stopAutoSave();
        long period = Math.max(1L, intervalSeconds) * 20L;
        saveTask = plugin.scheduler().globalTimer(
                () -> plugin.scheduler().async(this::saveNow), 1L, period);
    }

    public void stopAutoSave() {
        if (saveTask != null) {
            SchedulerUtil.cancel(saveTask);
            saveTask = null;
        }
    }

    /** 清理超过 days 天没再出现的记录。 */
    public synchronized int purge(int days) {
        if (days <= 0) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        int before = entries.size();
        entries.entrySet().removeIf(pair -> {
            if (pair.getValue().lastSeen() >= cutoff) {
                return false;
            }
            dirty.add(pair.getKey());
            return true;
        });
        return before - entries.size();
    }
}
