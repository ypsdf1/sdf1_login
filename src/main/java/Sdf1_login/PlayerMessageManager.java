package Sdf1_login;

import com.google.gson.*;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 玩家消息记录管理器（第66批，2026-11-02）。
 * <p>
 * 玩家发言时同步将消息写入 {@code playermsg/msg.json}，
 * 方便后续复盘追责，不依赖日志文件。
 * <p>
 * 写入格式：
 * <pre>
 * [玩家名]:消息内容  [2026年11月2日 12点26分]
 * </pre>
 * 玩家名与消息内容之间用冒号，消息内容与时间之间用 4 个空格分隔。
 */
public class PlayerMessageManager {

    private final Main plugin;
    private final File dataDir;
    private final File msgFile;

    /** 消息记录列表（内存缓存，启动时加载） */
    private final List<String> messages = new CopyOnWriteArrayList<>();

    /** 最大记录条数（防止文件过大） */
    private static final int MAX_MESSAGES = 5000;

    public PlayerMessageManager(Main plugin) {
        this.plugin = plugin;
        this.dataDir = new File(plugin.getDataFolder(), "playermsg");
        this.msgFile = new File(dataDir, "msg.json");
    }

    /** 初始化：提取资源文件 + 加载已有记录 */
    public void init() {
        // 提取文件到数据目录
        if (!dataDir.exists()) {
            dataDir.mkdirs();
        }
        boolean justExtracted = false;
        if (!msgFile.isFile()) {
            try (InputStream in = plugin.getResource("playermsg/msg.json")) {
                if (in != null) {
                    Files.copy(in, msgFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    justExtracted = msgFile.isFile();
                }
            } catch (Exception e) {
                plugin.getLogger().warning("[消息记录] 提取配置文件失败: " + e.getMessage());
            }
        }
        // ★ 第105批(2026-11-11)：备份前必须判定"现有文件是不是模板"。
        //   旧逻辑只靠 justExtracted 判断，但文件已存在且内容就是模板（从未写过消息）
        //   时 justExtracted=false，把模板当"现有记录"备份 → 所有轮转备份全变成 198B 模板文件。
        //   现在统一用 isTemplateContent() 判定：模板内容一律跳过备份。
        // ★ 第125批(2026-11-18)：模板不能吞掉真实记录——若 msg.json 当前是模板，但存在含真实记录的
        //   备份（msg.json.bak 或最新时间戳 msg.json.*），先把真实记录恢复为 msg.json 主文件，
        //   再走备份/加载。否则昨日真实记录滞留在 .bak、msg.json 主文件是模板 → 轮转备份漏掉真实记录。
        if (!justExtracted && isTemplateContent()) {
            File real = restoreLatestRealBackup();
            if (real != null) {
                plugin.getLogger().info("[消息记录] 主文件为模板，已从 " + real.getName()
                        + " 恢复真实记录，避免轮转备份丢失历史消息");
            }
        }
        if (!justExtracted && !isTemplateContent()) backupOnStartupIfNeeded();
        loadMessages();
    }

    /**
     * ★ 第105批：判定 msg.json 当前内容是否为 jar 内置模板（未写入过任何玩家消息）。
     * 模板特征：无"消息记录"数组，或数组为空。真实记录文件至少含 1 条玩家发言。
     */
    private boolean isTemplateContent() {
        try {
            if (!msgFile.isFile() || msgFile.length() <= 0L) return true;
            String content = Files.readString(msgFile.toPath(), StandardCharsets.UTF_8);
            JsonObject obj = new Gson().fromJson(content, JsonObject.class);
            if (obj == null) return true;
            JsonArray msgArray = obj.getAsJsonArray("消息记录");
            return msgArray == null || msgArray.size() == 0;
        } catch (Exception e) {
            // 读不出来（损坏/非JSON）按模板处理，避免把坏文件当记录备份
            return true;
        }
    }

    /**
     * ★ 第125批：若 msg.json 主文件是模板，查找含真实记录的备份并恢复为主文件。
     * 查找顺序：msg.json.bak（旧语义备份）→ 最新的时间戳备份 msg.json.*（按文件名时间戳倒序）。
     * 仅恢复「含非空 消息记录 数组」的备份。恢复成功返回该备份 File（调用方打日志），无则 null。
     */
    private File restoreLatestRealBackup() {
        File[] candidates = new File[]{ new File(dataDir, "msg.json.bak") };
        File[] tsFiles = dataDir.listFiles((dir, name) ->
                name.startsWith("msg.json.") && !name.equals("msg.json.bak"));
        if (tsFiles != null && tsFiles.length > 0) {
            // 按时间戳部分倒序（文件名形如 msg.json.202611180230，越大越新）
            java.util.Arrays.sort(tsFiles, (a, b) -> b.getName().compareTo(a.getName()));
            candidates = java.util.stream.Stream.concat(
                    java.util.stream.Stream.of(candidates[0]),
                    java.util.stream.Stream.of(tsFiles)).toArray(File[]::new);
        }
        for (File cand : candidates) {
            if (cand == null || !cand.isFile()) continue;
            try {
                String content = Files.readString(cand.toPath(), StandardCharsets.UTF_8);
                JsonObject obj = new Gson().fromJson(content, JsonObject.class);
                if (obj == null) continue;
                JsonArray arr = obj.getAsJsonArray("消息记录");
                if (arr != null && arr.size() > 0) {
                    Files.copy(cand.toPath(), msgFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    plugin.getLogger().info("[消息记录] 从备份 " + cand.getName()
                            + " 恢复 " + arr.size() + " 条真实记录到主文件（主文件原为模板）");
                    return cand;
                }
            } catch (Exception e) {
                plugin.getLogger().warning("[消息记录] 读取备份 " + cand.getName() + " 失败: " + e.getMessage());
            }
        }
        return null;
    }

    /**
     * ★ 第95批(2026-11-07) 重启备份。
     * 若 msg.json 已存在且非空（模板初始状态忽略），按启动时刻复制为
     * {@code msg.json.yyyyMMddHHmm}（分钟级时间戳），取代旧语义的 .bak。
     * 备份在加载之前执行，loadMessages 仍读取主文件。
     */
    private void backupOnStartupIfNeeded() {
        try {
            if (!msgFile.isFile() || msgFile.length() <= 0L) return;
            String ts = new SimpleDateFormat("yyyyMMddHHmm").format(new Date());
            String base = "msg.json." + ts;
            File bak = new File(dataDir, base);
            // 同一分钟内多次重启：追加序号 (.1/.2/...)，避免覆盖已有备份
            int seq = 1;
            while (bak.exists()) {
                bak = new File(dataDir, base + "." + seq);
                seq++;
            }
            Files.copy(msgFile.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.COPY_ATTRIBUTES);
            plugin.getLogger().info("[消息记录] 启动备份: msg.json → " + bak.getName());
        } catch (Exception e) {
            plugin.getLogger().warning("[消息记录] 启动备份失败: " + e.getMessage());
        }
    }

    /** 从文件加载已有消息记录 */
    private void loadMessages() {
        messages.clear();
        if (!msgFile.isFile()) return;

        try {
            String content = Files.readString(msgFile.toPath(), StandardCharsets.UTF_8);
            JsonObject obj = new Gson().fromJson(content, JsonObject.class);
            if (obj == null) return;

            JsonArray msgArray = obj.getAsJsonArray("消息记录");
            if (msgArray != null) {
                for (JsonElement el : msgArray) {
                    messages.add(el.getAsString());
                }
            }
            plugin.getLogger().info("[消息记录] 已加载 " + messages.size() + " 条历史记录");
        } catch (Exception e) {
            plugin.getLogger().warning("[消息记录] 加载历史失败: " + e.getMessage());
        }
    }

    /**
     * 记录玩家消息。
     * 在 AsyncChatEvent 中调用，必须是非阻塞的（异步写文件）。
     *
     * @param player 玩家
     * @param message 消息内容
     */
    public void recordMessage(Player player, String message) {
        String formatted = formatMessage(player.getName(), message);
        messages.add(formatted);

        // 超过上限时删除最早的
        while (messages.size() > MAX_MESSAGES) {
            messages.remove(0);
        }

        // 异步写文件
        saveMessageAsync();
    }

    /**
     * 格式化消息为标准格式。
     * 格式：[玩家名]:消息内容  [2026年11月2日 12点26分]
     *
     * <p>示例：example 玩家发了 hello 消息：
     * <pre>
     * [example]:hello  [2026年11月2日 12点26分]
     * </pre>
     * 注意：消息内容与时间之间是 4 个空格。
     */
    private String formatMessage(String playerName, String message) {
        String time = new SimpleDateFormat("yyyy年M月d日 H点m分")
                .format(new Date(System.currentTimeMillis()));
        return "[" + playerName + "]:" + message + "    [" + time + "]";
    }

    /** 异步保存消息到文件（原子写：临时文件 + move）
     *  ★ 第95批(2026-11-07): 输出改用 pretty 模式——每条消息独占一行，
     *    而非全部挤在一行紧凑 JSON；Gson 的 pretty 输出天然满足
     *    {"消息记录":["消息1","消息2"]} → 逐行竖排。 */
    private void saveMessageAsync() {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                List<String> toSave = new ArrayList<>(messages);

                JsonArray msgArray = new JsonArray();
                for (String m : toSave) {
                    msgArray.add(m);
                }

                JsonObject root = new JsonObject();
                root.add("消息记录", msgArray);
                root.addProperty("最后更新", System.currentTimeMillis());

                String json = new GsonBuilder()
                        .setPrettyPrinting()
                        .disableHtmlEscaping()
                        .create()
                        .toJson(root);

                File tempFile = new File(dataDir, "msg.json.tmp");
                Files.writeString(tempFile.toPath(),
                        json,
                        StandardCharsets.UTF_8);
                Files.move(tempFile.toPath(), msgFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                plugin.getLogger().warning("[消息记录] 保存失败: " + e.getMessage());
            }
        });
    }

    /**
     * 从内存中移除消息（被撤回的消息不记录）。
     *
     * @param playerName 玩家名
     * @param message 消息内容
     */
    public void removeMessage(String playerName, String message) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            String m = messages.get(i);
            if (m.startsWith("[" + playerName + "]:") && m.contains(message)) {
                messages.remove(i);
                break;
            }
        }
    }

    /** 获取消息记录（调试用） */
    public List<String> getMessages() {
        return new ArrayList<>(messages);
    }

    /** 按玩家名搜索消息 */
    public List<String> searchByPlayer(String playerName) {
        List<String> result = new ArrayList<>();
        for (String m : messages) {
            if (m.startsWith("[" + playerName + "]:")) {
                result.add(m);
            }
        }
        return result;
    }

    /** 清空所有消息记录 */
    public void clearMessages() {
        messages.clear();
        saveMessageAsync();
    }
}