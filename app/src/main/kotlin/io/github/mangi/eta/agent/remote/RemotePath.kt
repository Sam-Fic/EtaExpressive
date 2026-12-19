package io.github.mangi.eta.agent.remote

/**
 * 远程路径的拼接与边界判断。
 *
 * 放在协议层而不是某个适配器里，是因为界面也要用：选目录时「上一级能点到哪儿」
 * 和「这个路径还在不在允许的根里面」必须在**发请求之前**算出来，否则用户会先撞上
 * 服务端的一句拒绝，再自己去猜边界在哪。
 *
 * 分隔符按路径自身的风格选：hub 可能跑在 Linux（`/`）也可能跑在 Windows（`\`）。
 * 这里只做字符串处理，不碰文件系统——手机上根本没有那个文件系统。
 */
object RemotePath {

    /** 拼子路径：`/a/b` + `c` → `/a/b/c`；`/` + `c` → `/c`。 */
    fun child(parent: String, name: String): String {
        val separator = if (parent.contains('\\') && !parent.contains('/')) "\\" else "/"
        val base = parent.trimEnd('/', '\\')
        return if (base.isEmpty()) separator + name else base + separator + name
    }

    /**
     * 上一级；已经在根上（或根本没有分隔符）时返回 null。
     *
     * 返回 null 就是界面「上一级」按钮的禁用条件——比让它退到 `..` 再由服务端拒绝好，
     * 后者会让用户以为程序坏了。
     */
    fun parent(path: String): String? {
        val trimmed = path.trimEnd('/', '\\')
        if (trimmed.isEmpty()) return null
        val index = trimmed.indexOfLast { it == '/' || it == '\\' }
        if (index < 0) return null
        val head = trimmed.substring(0, index)
        // `/a` 的上一级是根，没有可展示的路径；`C:\a` 的上一级是 `C:\`。
        if (head.isEmpty()) return null
        return if (head.length == 2 && head[1] == ':') "$head\\" else head
    }

    /**
     * [path] 是否落在 [roots] 之内（含根本身）。
     *
     * 空 [roots] 恒真：那是服务端的语义（没有白名单 = 不限制），不是这里的漏洞。
     * 客户端守这条边界只为一件小事——别让用户点到一个建出来会被服务端拒掉的目录。
     */
    fun inside(path: String, roots: List<String>): Boolean {
        if (roots.isEmpty()) return true
        val target = normalize(path)
        return roots.any { root ->
            val base = normalize(root)
            target == base || target.startsWith("$base/")
        }
    }

    private fun normalize(path: String): String = path.trim().replace('\\', '/').trimEnd('/')
}
