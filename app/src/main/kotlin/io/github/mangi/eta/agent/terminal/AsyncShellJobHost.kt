package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.AgentLogger
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/**
 * 会话级后台 shell job 宿主：async job 的生命周期从 run 提升到会话。
 *
 * 父 run 正常发完最终答复（SUCCESS）不再杀 job——同一会话的后续 run 经 [AgentShellJobHosts]
 * 拿到同一实例，继续用 job_id 做 read_async_result / close / job_list；
 * 用户停止、设置变更、助手删除、技能撤销等取消路径显式调用 [killAll]。
 * 进程仍由启动它的 run 的 [ShellProcessSupervisor] 拉起，本类只接管记账、读取与终止，
 * 所以 job 存活不要求任何 run 级对象（controller、工具执行器）继续存活。
 * 有活 job 期间持有一份前台服务租约（与子代理组同一通道）：run 结束、UI 解绑后
 * 进程仍保活，job 不会因宿主进程死亡变成孤儿进程——孤儿进程的输出无人收。
 */
internal class AsyncShellJobHost(
    private val logger: AgentLogger,
    private val rootAvailable: () -> Boolean = { TerminalRuntime.rootAvailable },
    private val acquireLease: (id: String, onStop: () -> Unit) -> Boolean =
        { id, onStop -> TerminalRuntime.acquireUserTask(id, onStop) },
    private val releaseLease: (id: String) -> Unit = TerminalRuntime::releaseUserTask,
) {
    companion object {
        /** read_async_result 单次等待上限，与命令执行上限对齐，避免工具调用无限挂起。 */
        const val MAX_WAIT_MS = 180_000
        /** 后台 job 单流输出预算；超限丢尾部并标记截断。 */
        const val MAX_ASYNC_OUTPUT_CHARS = 64_000
        private const val MAX_OUTPUT_CHARS = 16_000
        /** 在册 job（含已终结）条数上限；超限先淘汰最老的终态 job，防止会话级驻留内存无上限。 */
        private const val MAX_TRACKED_JOBS = 16
    }

    /**
     * 一个后台 job 连同它的启动方 supervisor：终止与回收必须回到启动它的那个 supervisor 的记账里，
     * 而那个 supervisor 本身是 run 级的、随时可能已 beginClosing——两者互不影响。
     */
    class Job(
        val id: String,
        val supervisor: ShellProcessSupervisor,
        val process: Process,
        val stdout: ByteArrayOutputCollector,
        val stderr: ByteArrayOutputCollector,
        val command: String,
        val cwd: String,
        val identity: String,
        val environment: TerminalEnvironment,
        val mergeStderr: Boolean,
        val sessionId: String?,
        val startedAt: Long,
        val timeoutMs: Int,
    ) {
        /** 进程终结信号：read_async_result 靠它在服务端阻塞到终态，而不是靠模型轮询。 */
        val done: CountDownLatch = CountDownLatch(1)

        @Volatile
        var exitCode: Int? = null

        @Volatile
        var timedOut: Boolean = false

        @Volatile
        var completedAt: Long? = null

        lateinit var stdoutThread: Thread
        lateinit var stderrThread: Thread
        lateinit var waiterThread: Thread
    }

    private val jobs = LinkedHashMap<String, Job>()
    private val leaseId = "shelljob:" + UUID.randomUUID().toString().take(8)

    @Volatile
    private var leaseHeld = false

    /** run 级 controller 在 transferActiveProcess 临界区内调用：登记即脱离该 run 的回收网。 */
    fun register(job: Job) = synchronized(jobs) {
        jobs[job.id] = job
        var overflow = jobs.size - MAX_TRACKED_JOBS
        val evictable = jobs.values.filter { it.exitCode != null }
        for (evicted in evictable) {
            if (overflow <= 0) break
            // 只淘汰终态 job：释放收集器引用即可，进程与线程在 waiter 收尾时已经回收过。
            jobs.remove(evicted.id)
            overflow -= 1
        }
    }

    /**
     * 保活租约的申请入口——必须在 transferActiveProcess 返回后（supervisor 锁外）调用：
     * AgentExecutionService.acquire 自带同步锁，可能回调 onStop→killAll，不能嵌套进别的锁里。
     */
    fun ensureKeepAlive(job: Job) {
        val needed = synchronized(jobs) {
            !leaseHeld && jobs[job.id] === job && job.exitCode == null
        }
        if (!needed) return
        if (!acquireLease(leaseId) { killAll() }) return
        val keep = synchronized(jobs) {
            val stillNeeded = jobs[job.id] === job &&
                job.exitCode == null && jobs.values.any { it.exitCode != null }
            if (stillNeeded) leaseHeld = true
            stillNeeded
        }
        // 申请窗口内 job 恰好终态：waiter 当时还没租约可释放，多拿的一份在这里归还。
        if (!keep) releaseLease(leaseId)
    }

    /**
     * waiter 线程收尾时回调：最后一个活 job 进入终态即释放保活租约。
     * 幂等，且允许在 job 尚未登记时被调用（进程秒退的竞态），此时什么都不做。
     */
    fun onJobTerminated(job: Job) {
        if (releaseLeaseIfIdle()) releaseLease(leaseId)
        logger.debug { "Agent shell job terminated id=${job.id} exit=${job.exitCode} tracked=${jobCount()}" }
    }

    private fun releaseLeaseIfIdle(): Boolean = synchronized(jobs) {
        if (leaseHeld && jobs.values.none { it.exitCode == null }) {
            leaseHeld = false
            true
        } else {
            false
        }
    }

    fun hasRunning(): Boolean = synchronized(jobs) { jobs.values.any { it.exitCode == null } }

    fun jobCount(): Int = synchronized(jobs) { jobs.size }

    /**
     * 读取后台任务输出。
     *
     * [waitMs] 大于 0 时在服务端阻塞到进程退出或超时，模型一次调用即可拿到终态，
     * 不必靠反复 read_async_result 空轮询推进轮次；waitMs=0 保留即时快照语义。
     * 完成信号由 Job.done 给出，正常退出、超时杀进程、外部 close/killAll 都会触发，
     * 因此工具调用不会被永久挂住。仍返回 running=true 时附带 wait_hint 纠正模型行为。
     */
    fun read(
        jobId: String,
        offsetChars: Int,
        maxChars: Int,
        closeIfDone: Boolean,
        waitMs: Int,
    ): String {
        val job = synchronized(jobs) { jobs[jobId] }
            ?: return errorJson("JOB_NOT_FOUND", "未找到 async terminal job：$jobId")
        if (job.identity == "root" && !rootAvailable()) return errorJson("ROOT_REQUIRED", "Root 授权不可用")
        val effectiveWaitMs = waitMs.coerceIn(0, MAX_WAIT_MS)
        val waitStartedAt = System.currentTimeMillis()
        if (effectiveWaitMs > 0 && job.exitCode == null) {
            runCatching { job.done.await(effectiveWaitMs.toLong(), TimeUnit.MILLISECONDS) }
        }
        val waitedMs = System.currentTimeMillis() - waitStartedAt
        val done = job.exitCode != null
        if (done) {
            // 进程退出到读线程排空管道之间有窗口，有界 join 保证最后一次读取拿到完整输出。
            runCatching { if (job.stdoutThread.isAlive) job.stdoutThread.join(200) }
            runCatching { if (job.stderrThread.isAlive) job.stderrThread.join(200) }
        }
        val stdoutRaw = job.stdout.text()
        val stderrRaw = job.stderr.text()
        val merged = stdoutRaw
        val offset = offsetChars.coerceAtLeast(0).coerceAtMost(merged.length)
        val limit = maxChars.coerceIn(1, MAX_OUTPUT_CHARS)
        val slice = merged.substring(offset, (offset + limit).coerceAtMost(merged.length))
        if (done && closeIfDone) {
            close(jobId)
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal")
            .put("action", "read_async_result")
            .put("job_id", job.id)
            .put("session_id", job.sessionId ?: JSONObject.NULL)
            .put("environment", job.environment.wireName)
            .put("running", !done)
            .put("exit_code", job.exitCode ?: JSONObject.NULL)
            .put("timed_out", job.timedOut)
            .put("stdout", slice)
            .put("next_offset_chars", offset + slice.length)
            .put("total_chars", merged.length)
            .put("retained_chars", merged.length)
            .put("stdout_total_bytes", job.stdout.totalBytesRead())
            .put("stderr_total_bytes", job.stderr.totalBytesRead())
            .put("truncated", offset + slice.length < merged.length)
            .put("output_truncated", job.stdout.isTruncated() || job.stderr.isTruncated())
            .put("stderr", if (job.mergeStderr) "" else stderrRaw.truncateForJson())
            .put("stdout_truncated", job.stdout.isTruncated())
            .put("stderr_truncated", !job.mergeStderr && job.stderr.isTruncated())
            .put("waited_ms", waitedMs)
            .apply {
                if (!done) {
                    put(
                        "wait_hint",
                        "job 仍在运行；不要连续调用 read_async_result 空轮询，改用 wait_ms 覆盖剩余时长一次等到完成或超时"
                    )
                }
            }
            .toString()
    }

    /** terminal(action=job_list) 回执：本会话全部在册 job（含更早 run 启动的）。 */
    fun list(): String = listingJson().toString()

    /** 供跨 run handoff 注入的只读摘要；无在册 job 返回 null，调用方原样返回 prompt。 */
    fun handoffSummary(): JSONObject? = listingJson().takeIf { it.optInt("job_count") > 0 }

    /** 终止单个 job（action=close 的 job_id 分支）。 */
    fun close(jobId: String): Boolean {
        val job = synchronized(jobs) { jobs.remove(jobId) } ?: return false
        terminate(job)
        onJobTerminated(job)
        return true
    }

    /**
     * 取消路径：终止本会话全部在册 job。宿主本身保持可用——同一会话的下个 run 还能起新 job。
     * 终止与线程回收在后台线程完成；进程一死各 job 的 done 闩即放行，阻塞中的读取很快返回。
     */
    fun killAll() {
        val snapshot = synchronized(jobs) { jobs.values.toList().also { jobs.clear() } }
        val hadLease = synchronized(jobs) {
            if (leaseHeld) { leaseHeld = false; true } else false
        }
        if (hadLease) releaseLease(leaseId)
        if (snapshot.isEmpty()) return
        logger.info("Agent shell jobs killAll count=${snapshot.size} " +
            "running=${snapshot.count { it.exitCode == null }}")
        thread(name = "agent-shell-jobs-kill", isDaemon = true) {
            snapshot.forEach(::terminate)
        }
    }

    private fun listingJson(): JSONObject = synchronized(jobs) {
        val snapshot = jobs.values.toList()
        JSONObject()
            .put("ok", true)
            .put("tool", "terminal")
            .put("action", "job_list")
            .put("job_count", snapshot.size)
            .put("running_count", snapshot.count { it.exitCode == null })
            .put("jobs", JSONArray().apply { snapshot.forEach { put(row(it)) } })
            .put(
                "note",
                "job 归属会话而非本次 run；read_async_result 带 wait_ms 一次等到终态，close+job_id 终止不再需要的 job",
            )
    }

    private fun row(job: Job): JSONObject = JSONObject()
        .put("job_id", job.id)
        .put("running", job.exitCode == null)
        .put("exit_code", job.exitCode ?: JSONObject.NULL)
        .put("timed_out", job.timedOut)
        .put("command", job.command.take(160))
        .put("cwd", job.cwd)
        .put("identity", job.identity)
        .put("environment", job.environment.wireName)
        .put("started_at", job.startedAt)
        .put("finished_at", job.completedAt ?: JSONObject.NULL)
        .put("output_bytes", job.stdout.sizeBytes() + job.stderr.sizeBytes())
        .put("output_truncated", job.stdout.isTruncated() || job.stderr.isTruncated())

    private fun terminate(job: Job) {
        runCatching { job.supervisor.terminateAndReap(job.process) }
        runCatching { if (job.stdoutThread.isAlive) job.stdoutThread.join(500) }
        runCatching { if (job.stderrThread.isAlive) job.stderrThread.join(500) }
        runCatching { if (job.waiterThread.isAlive) job.waiterThread.join(500) }
        runCatching { job.supervisor.unregisterProcess(job.process) }
    }

    private fun String.truncateForJson(): String =
        if (length <= MAX_OUTPUT_CHARS) this else take(MAX_OUTPUT_CHARS) + "\n...[truncated]"

    private fun errorJson(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message.take(300))
            .toString()
}

/**
 * 会话 id → [AsyncShellJobHost] 的进程级注册表（与 AgentChildTaskGroups 同一模式）。
 *
 * 宿主以会话为唯一键：同一会话的每个 run 拿到同一实例，跨 run 找回旧 job；
 * 首个创建者的 logger / rootAvailable 被后续 run 复用——两者都是进程级稳定语义。
 */
internal object AgentShellJobHosts {
    /** 常驻宿主上限；超限时驱逐无在册 job 的空闲宿主，全忙则容忍短暂超额。 */
    private const val MAX_HOSTS = 32
    private val hosts = LinkedHashMap<String, AsyncShellJobHost>()

    /**
     * 生产构造点必须注入 keepAlive 通道（与子代理组一致 countsAsExecutingSession=false）；
     * 缺省通道仅服务单测——那里没有 app 上下文，租约天然退化为直通。
     */
    fun get(
        conversationId: String,
        logger: AgentLogger,
        rootAvailable: () -> Boolean,
        acquireLease: (id: String, onStop: () -> Unit) -> Boolean =
            { id, onStop -> TerminalRuntime.acquireUserTask(id, onStop) },
        releaseLease: (id: String) -> Unit = TerminalRuntime::releaseUserTask,
    ): AsyncShellJobHost = synchronized(hosts) {
        hosts[conversationId]?.let { return it }
        while (hosts.size >= MAX_HOSTS) {
            val idle = hosts.entries.firstOrNull { it.value.jobCount() == 0 } ?: break
            hosts.remove(idle.key)
        }
        AsyncShellJobHost(logger, rootAvailable, acquireLease, releaseLease).also { hosts[conversationId] = it }
    }
}
