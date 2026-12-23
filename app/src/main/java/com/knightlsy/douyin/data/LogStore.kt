package com.knightlsy.douyin.data

import android.content.Context
import android.content.SharedPreferences
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 全应用唯一的日志入口。
 *
 * ## 为什么是唯一入口
 *
 * 以前观测是散着的：解析有一套 [ParseDiag]、续火花有一套「模块自检卡」+
 * 诊断广播、hook 侧还有一套写远程偏好的诊断（写不进去，是死的）。
 * 每加一个功能就多一套诊断 UI / 诊断通道，用户看到的是好几处半真半假的状态，
 * 排查时要在几个地方来回对。
 *
 * 现在只留这一条路：App 的每一步操作、hook 在抖音进程里发生的每件事，
 * 全部 [log] 进同一个仓库，用户打开「设置 → 日志」就能看到全部。
 * 别的诊断机制一律删除，它们的内容改成往这里写日志。
 *
 * ## 结构
 *
 * - **内存**：环形保留最近 [MAX_MEMORY] 条，界面直接读它，不碰磁盘。
 * - **磁盘**：`files/logs/app.log`，超过 [MAX_FILE_BYTES] 滚动成 `app.log.1`，
 *   总量恒定 ≤ 1MB，绝不无限增长。
 * - **写入**：内存追加是同步的（微秒级），落盘一律丢给单线程 executor，
 *   任何调用方（包括 Compose 主线程、hook 广播接收线程）都不会被磁盘 IO 挡住。
 * - **重启不丢**：init 时把盘上尾部读回内存。
 *
 * ## 一行的格式
 *
 * `MM-dd HH:mm:ss.SSS 级别/来源 [tag] 消息`
 *
 * 例：`12-07 14:23:45.123 I/HOOK [spark] 会话列表读到 12 个`
 *
 * 级别 D/I/W/E，来源 APP/HOOK。毫秒时间戳是排查「同一秒里到底谁先谁后」的
 * 唯一依据 —— 续火花一轮里会有几十条日志挤在同一秒。
 *
 * ## 开关
 *
 * 持久化在 SharedPreferences，默认开启。关闭时丢弃新日志（内存和磁盘都不写），
 * 但会把「关闭」这个动作本身记下来，用户才知道日志为什么突然停了。
 */
object LogStore {

    enum class Level(val ch: Char) {
        DEBUG('D'), INFO('I'), WARN('W'), ERROR('E');

        companion object {
            // 用 values() 而不是 entries：LogStore 自己有个 entries() 函数，
            // 在这个作用域里写 entries 会有解析歧义的风险。
            fun of(ch: Char): Level = values().firstOrNull { it.ch == ch } ?: INFO
        }
    }

    /** 来源：APP = 本应用进程；HOOK = 抖音进程里的模块（经广播送回来）。 */
    enum class Source { APP, HOOK }

    data class Entry(
        val at: Long,
        val level: Level,
        val source: Source,
        val tag: String,
        val msg: String,
    ) {
        fun format(): String {
            val ts = if (at > 0L) TS.get()!!.format(Date(at)) else "--"
            return "$ts ${level.ch}/${source.name} [$tag] $msg"
        }
    }

    private const val PREFS = "log_store_prefs"
    private const val KEY_ENABLED = "log_enabled"
    private const val KEY_DETAIL_ENABLED = "log_detail_enabled"

    private const val DIR = "logs"
    private const val FILE = "app.log"
    private const val BACKUP_SUFFIX = ".1"

    /** 内存里保留的条数。界面读内存，不读盘。 */
    private const val MAX_MEMORY = 2000

    /** 单文件上限。超过就滚动到备份，总量 ≤ 2 × 512KB。 */
    private const val MAX_FILE_BYTES = 512L * 1024L

    /** 启动时最多把盘上最后这么多字节读回内存（比内存容量宽，够用）。 */
    private const val TAIL_READ_BYTES = 256 * 1024

    /** 单条消息上限。异常堆栈、整段 JSON 都可能被塞进来，不裁的话一条能占掉半个文件。 */
    private const val MAX_MSG_CHARS = 2000
    private const val MAX_TAG_CHARS = 24

    private val TS: ThreadLocal<SimpleDateFormat> = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    private val NEW_LINE = Regex(
        """^(\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) ([DIWE])/(APP|HOOK) \[([^\]]*)] (.*)$"""
    )
    private val LEGACY_LINE = Regex(
        """^(\d{2}-\d{2} \d{2}:\d{2}:\d{2}) \[([^\]]*)] (.*)$"""
    )

    private val lock = Any()
    private val memory = ArrayDeque<Entry>()

    /** 唯一的落盘线程。守护线程，进程退出不阻塞。 */
    private val io: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "log-store-io").apply { isDaemon = true }
    }

    @Volatile
    private var dir: File? = null
    private var prefs: SharedPreferences? = null

    /** 只在 setEnabled 里用来写 content_filter 那组（hook 侧要读），别处不要用。 */
    @Volatile
    private var appContext: Context? = null

    /** 以下三个只允许在 [io] 线程上读写（writer 的生命周期归它管）。 */
    private var out: BufferedWriter? = null
    private var writtenBytes = 0L

    @Volatile
    var enabled: Boolean = false
        private set

    /**
     * 详细日志开关（审查 S1：以前日志页这个开关只过滤列表显示，
     * 关了照样记录，名实不符）。关 = 不记录 DEBUG 与 HOOK 来源的
     * 详细条目；WARN/ERROR 恒记（与总开关同一原则，出问题时不能
     * 因为关了详细就连错误都没了）。默认开 = 改动前行为。
     * hook 侧仍会发广播过来，App 侧在这里丢弃不落盘。
     */
    @Volatile
    var detailEnabled: Boolean = true
        private set

    /**
     * 清空代次（审查 L3）：clear() 在调用线程同步递增并清内存，
     * 删盘排队到 io 线程。启动加载（io 线程）合并回内存前核对
     * 代次，期间清过就丢弃读到的旧条目，不让已清空的日志复活；
     * dump 读盘前同样核对（见 [diskStale]）。
     */
    @Volatile
    private var generation: Long = 0L

    /** 盘上还是清空前的内容（删除任务还没在 io 队列里跑到）。 */
    @Volatile
    private var diskStale: Boolean = false

    /** 在 Application.onCreate 里调用一次，之后 log() 才真正落日志。 */
    fun init(context: Context) {
        if (prefs != null) return
        val app = context.applicationContext
        appContext = app
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        // 先读本地开关再同步。旧写法先把默认值 false 写出去、再读真值，
        // 每次冷启动都把 hook 侧开关冲成关（审查条目 11）。
        enabled = p.getBoolean(KEY_ENABLED, false)
        detailEnabled = p.getBoolean(KEY_DETAIL_ENABLED, true)
        syncToRemote()
        val d = File(app.filesDir, DIR)
        if (!d.isDirectory() && !d.mkdirs()) {
            // 目录建不出来就只留内存日志：功能降级成「本次运行内可见」，不能因此崩
            return
        }
        dir = d
        val gen = generation
        submit { loadFromDisk(gen) }
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        prefs?.edit()?.putBoolean(KEY_ENABLED, value)?.apply()
        // 同步到 hook 能读到的那份：LSPosed 远程偏好 content_filter。
        // 旧写法写的是本 APK 私有目录的同名 XML —— 与守护进程那份互不相通，
        // hook 永远读不到开启状态，详细日志一条都到不了 App（审查条目 11）。
        syncToRemote()
        if (value) {
            log("log", "日志开关已开启")
        } else {
            /* 关闭即清空。
             *
             * 用户的语义是「关掉就是不想要这些数据了」，不是「暂停记录」。留着旧
             * 日志有两个坏处：下次再打开时开头混着上一轮的记录，看不出哪里是起点；
             * 而且开关关着却还占着磁盘，与「不给普通用户产生无用数据」的初衷相反。
             *
             * clear() 会把内存和磁盘上的 app.log / app.log.1 一起删掉，所以这里
             * 不再追加「已关闭」那条 —— 它会被自己立刻清掉，等于没写。
             */
            clear()
        }
    }

    fun isEnabled(): Boolean = enabled

    fun isDetailEnabled(): Boolean = detailEnabled

    /** 详细日志真开关（见 [detailEnabled]）。只影响之后的记录，不清已有。 */
    fun setDetailEnabled(value: Boolean) {
        if (detailEnabled == value) return
        detailEnabled = value
        prefs?.edit()?.putBoolean(KEY_DETAIL_ENABLED, value)?.apply()
        // 这条本身是 INFO/APP，关详细时也过得了门，用户能看出分界点
        log(
            "log",
            if (value) "详细日志已开启（记录调试与抖音进程日志）"
            else "详细日志已关闭（不再记录调试与抖音进程日志，警告/错误仍记录）",
        )
    }

    /**
     * 记录门：WARN/ERROR 恒记；总开关关时丢 D/I；
     * 详细关时再丢 DEBUG 与 HOOK 来源（INFO/APP 保留）。
     */
    private fun shouldRecord(level: Level, source: Source): Boolean {
        if (level >= Level.WARN) return true
        if (!enabled) return false
        if (!detailEnabled && (level == Level.DEBUG || source == Source.HOOK)) {
            return false
        }
        return true
    }

    /**
     * 把本地开关写进 LSPosed 远程偏好（hook 侧读的那份）。
     * 服务未连接时写不进去：本地值先留着，[com.zz.douyin.XposedServiceBridge]
     * 绑定成功时会再调一次补同步。commit 失败记 W 级（始终落盘）不静默。
     */
    @JvmStatic
    fun syncToRemote() {
        runCatching {
            val remote = com.zz.douyin.XposedServiceBridge.prefs(
                com.zz.douyin.FilterPreferences.NAME
            ) ?: return
            val ok = remote.edit()
                .putBoolean(com.zz.douyin.FilterPreferences.KEY_LOG_ENABLED, enabled)
                .commit()
            if (!ok) {
                log(Level.WARN, Source.APP, "log", "日志开关写远程偏好失败，hook 侧可能读不到")
            }
        }
    }

    /** 写一条 INFO / APP 日志。兼容旧调用点。 */
    @JvmStatic
    fun log(tag: String, msg: String) = log(Level.INFO, Source.APP, tag, msg)

    /** 带级别和来源的完整入口。 */
    @JvmStatic
    fun log(level: Level, source: Source, tag: String, msg: String) {
        /* 开关只管详细日志（DEBUG/INFO）。WARN/ERROR 始终记录。
         *
         * 日志默认关闭是为了不给普通用户持续产生数据，但如果连错误也不记，
         * 出问题时就真的什么都没了 —— 得先想起去开开关、再重现一遍才有东西看。
         * 警告和错误正常使用几乎不产生，留着它们等于自带一个「最近出过什么问题」
         * 的记录，成本极低。
         */
        if (!shouldRecord(level, source)) return
        append(level, source, tag, msg)
    }

    @JvmStatic
    fun d(tag: String, msg: String) = log(Level.DEBUG, Source.APP, tag, msg)

    @JvmStatic
    fun i(tag: String, msg: String) = log(Level.INFO, Source.APP, tag, msg)

    @JvmStatic
    fun w(tag: String, msg: String) = log(Level.WARN, Source.APP, tag, msg)

    @JvmStatic
    fun e(tag: String, msg: String) = log(Level.ERROR, Source.APP, tag, msg)

    /** hook 侧日志专用入口（Java 侧调用）：级别用字符传，来源固定 HOOK。 */
    @JvmStatic
    fun logFromHook(level: Char, tag: String, msg: String) =
        logAt(System.currentTimeMillis(), Level.of(level), Source.HOOK, tag, msg)

    /**
     * 带时间戳的 hook 入口。
     *
     * hook 侧的日志可能先在进程里攒着（onPackageReady 阶段还没有 Context），
     * 等拿到 Context 才发出来 —— 到达 App 的时刻和它真正发生的时刻差了几秒甚至几分钟。
     * 保留发生时刻，「模块装载那几行到底先于还是后于读取」才排得对。
     */
    @JvmStatic
    fun logFromHook(at: Long, level: Char, tag: String, msg: String) =
        logAt(at, Level.of(level), Source.HOOK, tag, msg)

    /**
     * 通用入口（可指定时间）。开关语义与 [log] 统一（见 [shouldRecord]）：
     * 总开关管 D/I、详细开关管 DEBUG/HOOK，W/E 始终记录。
     */
    @JvmStatic
    fun logAt(at: Long, level: Level, source: Source, tag: String, msg: String) {
        if (!shouldRecord(level, source)) return
        append(at, level, source, tag, msg)
    }

    private fun append(level: Level, source: Source, tag: String, msg: String) =
        append(System.currentTimeMillis(), level, source, tag, msg)

    private fun append(at: Long, level: Level, source: Source, tag: String, msg: String) {
        val entry = Entry(at, level, source, cleanTag(tag), cleanMsg(msg))
        synchronized(lock) {
            memory.addLast(entry)
            while (memory.size > MAX_MEMORY) memory.removeFirst()
        }
        val target = dir ?: return
        submit { writeLine(target, entry.format()) }
    }

    /**
     * 导出日志（时间正序，换行分隔）。默认全量（含轮转备份，
     * 总量受磁盘 1MB 上限约束）；[maxLines] 可只取最近多少条。
     *
     * 含轮转备份 app.log.1（审查 L2）：内存只保留最近 [MAX_MEMORY] 条，
     * 只导内存会把已轮转到备份文件的旧日志漏掉。做法是盘上
     * （备份 + 当前）与内存按行做多重集并集：盘上有而内存已淘汰的
     * 补回来，内存里还没落盘的也带上，重复行按计数抵扣不翻倍。
     * 清空后删盘任务还没跑完时（[diskStale]）只导内存，
     * 不把刚清掉的内容从盘上读回来（审查 L3）。
     */
    @JvmOverloads
    fun dump(maxLines: Int = Int.MAX_VALUE): String {
        val gen = generation
        val memoryLines = synchronized(lock) { memory.map { it.format() } }
        val target = dir
        val diskLines = if (target == null || diskStale) {
            emptyList()
        } else {
            runCatching {
                val backup = File(target, FILE + BACKUP_SUFFIX)
                val current = File(target, FILE)
                val lines = mutableListOf<String>()
                if (backup.isFile) lines += readAllLines(backup)
                if (current.isFile) lines += readAllLines(current)
                lines
            }.getOrDefault(emptyList())
        }
        // 读盘期间被清空：盘上读到的是旧内容，作废，只用清空后的内存
        val merged = if (generation != gen || diskLines.isEmpty()) {
            memoryLines
        } else {
            val onDisk = diskLines.groupingBy { it }.eachCount().toMutableMap()
            val notYetOnDisk = memoryLines.filter { line ->
                val count = onDisk[line] ?: 0
                if (count > 0) {
                    onDisk[line] = count - 1
                    false
                } else {
                    true
                }
            }
            diskLines + notYetOnDisk
        }
        val from = (merged.size - maxLines.coerceAtLeast(0)).coerceAtLeast(0)
        return merged.subList(from, merged.size).joinToString("\n")
    }

    /** 读整文件行（单文件上限 512KB，导出时读一次可接受）。 */
    private fun readAllLines(file: File): List<String> =
        file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }

    /**
     * 脱敏导出：日志可能含作品标题、昵称、链接、会话 ID 片段（审查条目 11）。
     * 抹掉 URL、长数字 ID、长 token 串，保留时间/级别/tag 与事件骨架，
     * 排查结构还在，但发给别人时不带个人内容。
     */
    fun dumpRedacted(maxLines: Int = Int.MAX_VALUE): String =
        redact(dump(maxLines))

    /**
     * 纯函数脱敏，单测覆盖（审查 L1 加强）。
     *
     * 顺序即优先级：先抹 URL/URI/路径/文件名，再抹标题/昵称等
     * 个人内容，最后抹数字与字母数字 ID。保留时间/级别/tag 与
     * 事件骨架（「开始下载: <title>」仍看得出发生了什么）。
     * 短 ID 也抹：5 位以上纯数字、8 位以上含数字的字母数字串
     * （任务 id 片段、短链码、会话 id）；纯字母词（app_parse 等
     * 枚举）不含数字，不误伤。标题按已知日志句式抹：
     * 「开始下载/解析成功/成功/失败/异常: 标题（…）/ → …」。
     */
    internal fun redact(text: String): String {
        var out = text
        // 邮箱先抹（域名正则只会抹掉 @ 后半截，留下用户名）
        out = out.replace(Regex("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+"), "<email>")
        // 链接与 Uri（含短链、content:// 媒体 Uri）
        out = out.replace(Regex("https?://\\S+"), "<url>")
        out = out.replace(Regex("content://\\S+"), "<uri>")
        out = out.replace(
            Regex("\\b[\\w-]+\\.(?:com|cn|net|org)(?:/\\S*)?"),
            "<url>",
        )
        // 本地路径（/storage/...、/data/... 等）与裸媒体文件名
        out = out.replace(
            Regex("/(?:storage|data|sdcard|mnt|home|Users)/\\S*"),
            "<path>",
        )
        out = out.replace(
            Regex("[^\\s\\[\\]()（）]+\\.(?:mp4|mp3|m4a|mov|jpg|jpeg|png|webp|gif)\\b"),
            "<file>",
        )
        // 昵称：@昵称、作者/昵称字段
        out = out.replace(Regex("@[^\\s,，;；:：)）]+"), "@<name>")
        out = out.replace(
            Regex("(作者|昵称|author|nickname)(\\s*[:：=]\\s*)[^\\s,，;；)）]+"),
            "$1$2<name>",
        )
        // 标题：显式字段、《书名号》、已知句式冒号后的标题段
        out = out.replace(
            Regex("(标题|title)(\\s*[:：=]\\s*).+?(?=\\s*[（(]|\\s*→|\\n|$)"),
            "$1$2<title>",
        )
        out = out.replace(Regex("《[^》]+》"), "《<title>》")
        out = out.replace(
            Regex(
                "(?<![\\u4e00-\\u9fff])(开始下载|解析成功|部分成功|成功|失败|异常)(\\s*[:：]\\s*)" +
                    ".+?(?=\\s*[（(]|\\s*→|\\n|$)"
            ),
            "$1$2<title>",
        )
        // 带标签的 ID（作品/会话/aid/uid/id 后面的短串也抹）
        out = out.replace(
            Regex("(作品|会话|aid|uid|id)(\\s*[:：=]?\\s*)[A-Za-z0-9_-]{4,}"),
            "$1$2<id>",
        )
        // 长 token、含数字的字母数字 ID、5 位以上纯数字（作品/会话/手机号）
        out = out.replace(Regex("\\b[A-Za-z0-9_\\-]{24,}\\b"), "<token>")
        out = out.replace(
            Regex("\\b(?=[A-Za-z0-9_-]*\\d)[A-Za-z0-9_-]{8,}\\b"),
            "<id>",
        )
        out = out.replace(Regex("\\b\\d{5,}\\b"), "<id>")
        return out
    }

    /**
     * 取某个 tag 在 [since] 之后的日志文本。
     *
     * 解析失败时错误弹窗里折叠的那段诊断走这里 —— 它以前由 [ParseDiag] 自己
     * 存一份环形缓冲，现在直接查统一日志，不再有两份数据。
     *
     * @return 没有匹配时返回 null（调用方据此决定要不要附诊断）
     */
    fun dumpFiltered(tag: String, since: Long, maxLines: Int): String? = synchronized(lock) {
        val hit = memory.filter { it.tag == tag && it.at >= since }
        if (hit.isEmpty()) return null
        hit.takeLast(maxLines).joinToString("\n") { it.format() }
    }

    /** 内存里的全部条目（第二批的按 tag 过滤 / 搜索直接用它）。 */
    fun entries(): List<Entry> = synchronized(lock) { memory.toList() }

    /**
     * 清空内存与磁盘上的全部日志（审查 L3 顺序化）。
     *
     * 代次在调用线程同步递增：启动加载若还没合并，先到的旧条目
     * 会因代次不符被丢弃；dump 在删盘完成前只读内存。
     * 删盘本身仍排 io 队列，与写行/加载同线程串行，不竞态。
     */
    fun clear() {
        val gen: Long
        synchronized(lock) {
            generation++
            gen = generation
            memory.clear()
            // 与代次同临界区置位：dump 若在两者之间读盘，
            // 会把刚清掉的旧日志又导出来
            if (dir != null) diskStale = true
        }
        val target = dir ?: return
        submit {
            closeWriter()
            deleteOrTruncate(File(target, FILE))
            deleteOrTruncate(File(target, FILE + BACKUP_SUFFIX))
            writtenBytes = 0L
            // 期间又清过一次时，更新的那次删除任务负责复位
            if (generation == gen) diskStale = false
        }
    }

    /** 删不掉就截断：旧日志不能在下次启动时复活。 */
    private fun deleteOrTruncate(file: File) {
        if (!file.exists() || file.delete()) return
        runCatching { FileOutputStream(file, false).close() }
    }

    fun lineCount(): Int = synchronized(lock) { memory.size }

    // ── 落盘（只在 io 线程上跑）──

    private fun submit(task: () -> Unit) {
        try {
            io.execute(task)
        } catch (_: Throwable) {
            // executor 只有进程退出才会拒绝，丢弃即可，绝不能把异常抛回调用方
        }
    }

    private fun writeLine(target: File, line: String) {
        try {
            var writer = out
            if (writer == null) {
                val file = File(target, FILE)
                writtenBytes = if (file.isFile) file.length() else 0L
                writer = BufferedWriter(
                    OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8)
                )
                out = writer
            }
            val cost = line.toByteArray(Charsets.UTF_8).size + 1L
            if (writtenBytes + cost > MAX_FILE_BYTES) {
                rotate(target)
                val fresh = BufferedWriter(
                    OutputStreamWriter(FileOutputStream(File(target, FILE), true), Charsets.UTF_8)
                )
                out = fresh
                writtenBytes = 0L
                fresh.write(line)
                fresh.newLine()
                fresh.flush()
                writtenBytes = cost
                return
            }
            writer.write(line)
            writer.newLine()
            // 每条 flush：日志的价值就在「进程被杀前那条也留下了」，攒着不刷等于丢
            writer.flush()
            writtenBytes += cost
        } catch (_: Throwable) {
            closeWriter()
        }
    }

    /** 滚动：当前文件改名为备份，旧备份直接删。总量恒定，绝不无限增长。 */
    private fun rotate(target: File) {
        closeWriter()
        val current = File(target, FILE)
        val backup = File(target, FILE + BACKUP_SUFFIX)
        if (backup.exists()) backup.delete()
        if (current.exists() && !current.renameTo(backup)) {
            // 改名失败还继续 append 会让文件无上限增长，截断保上限
            deleteOrTruncate(current)
        }
        writtenBytes = 0L
    }

    private fun closeWriter() {
        try {
            out?.close()
        } catch (_: Throwable) {
        }
        out = null
    }

    /**
     * 启动时把盘上尾部读回内存：轮转备份 app.log.1 + 当前文件
     * 合并（审查 L2，以前只读当前文件，备份里的旧日志重启后
     * 界面与导出都看不到）。读到的都是更早的条目，插到队首；
     * init 后新写的条目若已落盘会同时出现在两边，按格式化行
     * 多重集抵扣去重。期间被清空（代次变化）则整批丢弃（L3）。
     */
    private fun loadFromDisk(gen: Long) {
        val target = dir ?: return
        val parsed = try {
            val backup = File(target, FILE + BACKUP_SUFFIX)
            val current = File(target, FILE)
            val lines = mutableListOf<String>()
            if (backup.isFile) lines += readTailLines(backup)
            if (current.isFile) lines += readTailLines(current)
            lines.mapNotNull { parseLine(it) }
        } catch (_: Throwable) {
            return
        }
        if (parsed.isEmpty()) return
        synchronized(lock) {
            if (generation != gen) return
            val inMemory = memory.map { it.format() }
                .groupingBy { it }.eachCount().toMutableMap()
            val fromDisk = parsed.filter { entry ->
                val line = entry.format()
                val count = inMemory[line] ?: 0
                if (count > 0) {
                    inMemory[line] = count - 1
                    false
                } else {
                    true
                }
            }
            val merged = ArrayDeque<Entry>(MAX_MEMORY + 16)
            merged.addAll(fromDisk)
            // init 之后、读盘完成之前新写的条目已经在内存里，时间上更晚，排在后面
            merged.addAll(memory)
            while (merged.size > MAX_MEMORY) merged.removeFirst()
            memory.clear()
            memory.addAll(merged)
        }
    }

    private fun readTailLines(file: File): List<String> {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            val from = (length - TAIL_READ_BYTES).coerceAtLeast(0L)
            raf.seek(from)
            val buffer = ByteArray((length - from).toInt())
            raf.readFully(buffer)
            var text = String(buffer, Charsets.UTF_8)
            if (from > 0L) {
                // 从中间切入时第一行可能是残缺的，丢掉
                val newline = text.indexOf('\n')
                text = if (newline >= 0) text.substring(newline + 1) else ""
            }
            return text.split('\n').filter { it.isNotBlank() }
        }
    }

    private fun parseLine(raw: String): Entry? {
        NEW_LINE.matchEntire(raw)?.let { m ->
            return Entry(
                at = parseTime(m.groupValues[1], true),
                level = Level.of(m.groupValues[2][0]),
                source = Source.valueOf(m.groupValues[3]),
                tag = m.groupValues[4],
                msg = m.groupValues[5],
            )
        }
        // 旧版本格式（`MM-dd HH:mm:ss [tag] msg`）：升级后盘上老日志照样能读
        LEGACY_LINE.matchEntire(raw)?.let { m ->
            return Entry(
                at = parseTime(m.groupValues[1], false),
                level = Level.INFO,
                source = Source.APP,
                tag = m.groupValues[2],
                msg = m.groupValues[3],
            )
        }
        return Entry(0L, Level.INFO, Source.APP, "legacy", raw)
    }

    private fun parseTime(text: String, millis: Boolean): Long {
        val pattern = if (millis) "yyyy-MM-dd HH:mm:ss.SSS" else "yyyy-MM-dd HH:mm:ss"
        return try {
            val cal = java.util.Calendar.getInstance()
            val withYear = "${cal.get(java.util.Calendar.YEAR)}-$text"
            val parsed = SimpleDateFormat(pattern, Locale.US).parse(withYear)?.time ?: 0L
            // 12 月的日志 1 月读回不能变成今年 12 月（未来）：退一年
            if (parsed > System.currentTimeMillis() + 24L * 3600_000L) {
                cal.timeInMillis = parsed
                cal.add(java.util.Calendar.YEAR, -1)
                cal.timeInMillis
            } else {
                parsed
            }
        } catch (_: Throwable) {
            0L
        }
    }

    // ── 入库前的净化 ──

    /** tag 里带 `]` 会让盘上的行解析不出 tag（正则按 `]` 收尾），统一摘掉并限长。 */
    private fun cleanTag(tag: String): String {
        val t = tag.replace(']', '(').replace('\n', ' ').replace('\r', ' ').trim()
        return if (t.length <= MAX_TAG_CHARS) t else t.substring(0, MAX_TAG_CHARS)
    }

    /**
     * 消息必须压成一行。
     *
     * 盘上是「一条一行」按行回读（[parseLine]），消息里带真换行的话，异常堆栈会被
     * 切成十几行，重启后回读时后十几行全部解析失败 —— 恰恰是最需要的那条丢了。
     * 换行转成字面量 `\n`，肉眼仍能看出「这里原来是断行」。
     */
    private fun cleanMsg(msg: String): String {
        val flat = msg
            .replace("\r\n", "\\n")
            .replace("\n", "\\n")
            .replace("\r", "\\n")
        return if (flat.length <= MAX_MSG_CHARS) flat else flat.substring(0, MAX_MSG_CHARS) + "…(截断)"
    }
}
