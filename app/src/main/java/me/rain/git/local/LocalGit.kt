package me.rain.git.local

import me.rain.git.github.RemoteRepo
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.ListBranchCommand
import org.eclipse.jgit.diff.DiffFormatter
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.lib.BranchTrackingStatus
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class LocalGit(private val token: () -> String?) {

    private class CloneProgressMonitor(
        private val onProgress: (String, Float?) -> Unit
    ) : ProgressMonitor {
        private var totalTasks = 0
        private var completedTasks = 0
        private var currentTask = "准备克隆"
        private var totalWork = ProgressMonitor.UNKNOWN
        private var completedWork = 0

        override fun start(totalTasks: Int) {
            this.totalTasks = totalTasks.coerceAtLeast(1)
            completedTasks = 0
            onProgress(currentTask, 0f)
        }

        override fun beginTask(title: String, totalWork: Int) {
            currentTask = title.ifBlank { "正在克隆" }
            this.totalWork = totalWork
            completedWork = 0
            publish()
        }

        override fun update(completed: Int) {
            completedWork = (completedWork + completed).coerceAtLeast(0)
            publish()
        }

        override fun endTask() {
            completedTasks = (completedTasks + 1).coerceAtMost(totalTasks)
            publish()
        }

        override fun isCancelled(): Boolean = false
        override fun showDuration(enabled: Boolean) = Unit

        private fun publish() {
            val fraction = if (totalWork > 0) {
                (completedWork.toFloat() / totalWork).coerceIn(0f, 1f)
            } else 0f
            val overall = ((completedTasks + fraction) / totalTasks.coerceAtLeast(1))
                .coerceIn(0f, 1f)
            onProgress(currentTask, overall)
        }
    }
    private fun auth(): CredentialsProvider = UsernamePasswordCredentialsProvider(
        "x-access-token", token() ?: throw IOException("GitHub 登录已失效")
    )

    // JGit 6.10's automatic GC uses java.lang.ProcessHandle, unavailable on Android.
    // Both limits must be disabled: JGit checks pack count separately from loose objects.
    // Keep this in sync with the targeted ProcessHandle rule in proguard-rules.pro.
    private fun openGit(dir: File): Git {
        val git = Git.open(dir)
        try {
            val config = git.repository.config
            if (config.getString("gc", null, "auto") != "0" ||
                config.getString("gc", null, "autoPackLimit") != "0") {
                config.setInt("gc", null, "auto", 0)
                config.setInt("gc", null, "autoPackLimit", 0)
                config.save()
            }
            return git
        } catch (error: Exception) {
            git.close()
            throw error
        }
    }

    fun directory(root: File, repo: RemoteRepo): File {
        require(Regex("[A-Za-z0-9_.-]+").matches(repo.owner) && Regex("[A-Za-z0-9_.-]+").matches(repo.name))
        return File(root, "${repo.owner}--${repo.name}")
    }

    fun branchDirectory(root: File, repo: RemoteRepo, branch: String): File {
        val base = directory(root, repo)
        if (branch == repo.defaultBranch &&
            (!isRepo(base) || runCatching { currentBranch(base) == branch }.getOrDefault(false))) return base
        require(org.eclipse.jgit.lib.Repository.isValidRefName("refs/heads/$branch")) { "分支名称不合法" }
        val safe = branch.replace(Regex("[^A-Za-z0-9._-]"), "_").take(32).ifBlank { "branch" }
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(branch.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }
        return File(root, "${base.name}--branch-$safe-$hash")
    }

    fun isRepo(dir: File) = dir.isDirectory && File(dir, ".git").exists()

    fun remoteBranches(repo: RemoteRepo): List<String> =
        Git.lsRemoteRepository().setRemote(repo.cloneUrl).setHeads(true)
            .setCredentialsProvider(auth()).call()
            .map { it.name.removePrefix("refs/heads/") }.distinct().sorted()

    fun currentBranch(dir: File): String? = openGit(dir).use { it.repository.branch }

    fun clone(
        repo: RemoteRepo,
        root: File,
        branch: String = repo.defaultBranch,
        targetDir: File = directory(root, repo),
        allBranches: Boolean = true,
        onProgress: (String, Float?) -> Unit = { _, _ -> }
    ): File {
        val dir = targetDir
        require(!isRepo(dir)) { "仓库已存在，请直接打开" }
        require(!dir.exists() || dir.listFiles()?.all { it.name == "dist" } == true) { "目标目录包含其他文件" }
        val temporary = File(root, ".rain-clone-${java.util.UUID.randomUUID()}")
        try {
            Git.cloneRepository().setURI(repo.cloneUrl).setDirectory(temporary)
                .setCredentialsProvider(auth())
                .setCloneAllBranches(allBranches)
                .setBranch(branch)
                .setNoCheckout(true)
                .setProgressMonitor(CloneProgressMonitor(onProgress))
                // Clone initializes .git/config before invoking this callback.
                // Update the file directly; do not open a second repository while
                // CloneCommand is still downloading and indexing the pack.
                .setTransportConfigCallback {
                    File(temporary, ".git/config").appendText(
                        "\n[gc]\n\tauto = 0\n\tautoPackLimit = 0\n",
                        Charsets.UTF_8
                    )
                }
                .call().use { }

            // Checkout in a fresh Git instance, after CloneCommand has completely
            // finished. This isolates pack-object inflation from CloneCommand's
            // internal checkout lifecycle on Android.
            onProgress("正在检出文件", 0.97f)
            openGit(temporary).use { git ->
                git.checkout().setName(branch).call()
            }

            // CloneCommand has already fetched the requested refs. Persist the
            // expected mapping without fetching the same pack a second time.
            // The redundant second fetch re-parses the pack immediately after clone
            // and can expose closed-Inflater reuse problems on Android/JGit.
            val fetchSpec = if (allBranches) {
                "+refs/heads/*:refs/remotes/origin/*"
            } else {
                "+refs/heads/$branch:refs/remotes/origin/$branch"
            }
            onProgress("正在校验克隆结果", 0.96f)
            openGit(temporary).use { git ->
                git.repository.config.setString("remote", "origin", "fetch", fetchSpec)
                git.repository.config.save()
                require(git.repository.resolve("refs/remotes/origin/$branch") != null) {
                    "克隆后未找到 origin/$branch，请检查远端分支和网络"
                }
            }
            onProgress("克隆完成，正在整理文件", 0.99f)
            val oldDist = File(dir, "dist")
            require(!oldDist.exists() || !File(temporary, "dist").exists()) {
                "远端仓库包含 dist，请先移动本地下载目录后重试"
            }
            excludeDist(temporary)
            val backup = File(root, ".rain-downloads-${java.util.UUID.randomUUID()}")
            val hadDirectory = dir.exists()
            if (hadDirectory) require(dir.renameTo(backup)) { "无法保留已有下载目录" }
            if (!temporary.renameTo(dir)) {
                if (hadDirectory && !backup.renameTo(dir)) throw IOException("克隆未完成，原下载文件保留在 ${backup.path}")
                throw IOException("无法完成仓库克隆")
            }
            val preservedDist = File(backup, "dist")
            if (preservedDist.exists() && !preservedDist.renameTo(File(dir, "dist"))) {
                throw IOException("仓库已克隆，原下载文件保留在 ${preservedDist.path}，请手动移入 dist")
            }
            if (hadDirectory) backup.delete()
            return dir
        } finally { temporary.deleteRecursively() }
    }

    data class Snapshot(
        val branch: String, val staged: List<String>, val changed: List<String>,
        val untracked: List<String>, val deleted: List<String>, val conflicts: List<String>,
        val history: List<String>, val branches: List<String>,
        val ahead: Int? = null, val behind: Int? = null,
        val stashes: List<StashEntry> = emptyList(), val tags: List<String> = emptyList(),
        val added: List<String> = emptyList(), val removed: List<String> = emptyList()
    )

    data class StashEntry(val id: String, val name: String)

    fun snapshot(dir: File): Snapshot = openGit(dir).use { git ->
        val status = git.status().call()
        val tracking = runCatching { BranchTrackingStatus.of(git.repository, git.repository.branch) }.getOrNull()
        Snapshot(
            git.repository.branch ?: "DETACHED",
            (status.added + status.changed + status.removed).sorted(),
            status.modified.sorted(), status.untracked.sorted(), status.missing.sorted(),
            status.conflicting.sorted(),
            if (git.repository.resolve("HEAD") == null) emptyList() else git.log().setMaxCount(40).call().map { "${it.name}  ${it.shortMessage}" },
            git.branchList().setListMode(ListBranchCommand.ListMode.ALL).call()
                .map { it.name.removePrefix("refs/heads/").removePrefix("refs/remotes/") }.sorted(),
            tracking?.aheadCount, tracking?.behindCount,
            git.stashList().call().map { StashEntry(it.name, it.shortMessage) },
            git.tagList().call().map { it.name.removePrefix("refs/tags/") },
            added = status.added.sorted(), removed = status.removed.sorted()
        )
    }

    fun fetch(dir: File) = openGit(dir).use { git ->
        git.fetch().setCredentialsProvider(auth()).call()
        "Fetch 完成"
    }

    fun forcePull(dir: File): String = openGit(dir).use { git ->
        val fullBranch = git.repository.fullBranch
        require(fullBranch != null && fullBranch.startsWith(Constants.R_HEADS)) {
            "请先切换到本地分支"
        }
        val branch = fullBranch.removePrefix(Constants.R_HEADS)
        git.fetch().setRemote("origin").setCredentialsProvider(auth()).call()

        if (git.repository.repositoryState == org.eclipse.jgit.lib.RepositoryState.MERGING ||
            git.repository.repositoryState == org.eclipse.jgit.lib.RepositoryState.MERGING_RESOLVED) {
            git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("HEAD").call()
        }

        val remoteRef = "refs/remotes/origin/$branch"
        require(git.repository.resolve(remoteRef) != null) {
            "远端不存在 origin/$branch，已停止重置"
        }
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef(remoteRef).call()

        val status = git.status().call()
        val cleanPaths = (status.untracked + status.untrackedFolders).filterNot {
            it == "dist" || it.startsWith("dist/")
        }.toSet()
        if (cleanPaths.isNotEmpty()) {
            git.clean().setForce(false).setCleanDirectories(true).setIgnore(true)
                .setPaths(cleanPaths).call()
        }
        "已强制同步 origin/$branch；本地未提交修改已丢弃"
    }

    fun pull(dir: File): String = openGit(dir).use { git ->
        val result = git.pull().setCredentialsProvider(auth()).call()
        if (!result.isSuccessful) throw IOException("Pull 未成功，请检查合并冲突")
        "Pull 成功"
    }

    fun pullThenCommit(dir: File, message: String, name: String, email: String): String {
        require(message.isNotBlank()) { "提交说明不能为空" }
        require(name.isNotBlank() && email.contains('@')) { "请在设置中填写 Git 作者和邮箱" }
        return openGit(dir).use { git ->
            val repository = git.repository
            val fullBranch = repository.fullBranch
            require(fullBranch != null && fullBranch.startsWith(Constants.R_HEADS)) {
                "当前处于游离 HEAD 状态，请先切换到本地分支"
            }
            val branch = fullBranch.removePrefix(Constants.R_HEADS)
            val remote = repository.config.getString("branch", branch, "remote")
                ?.takeIf { it.isNotBlank() && it != "." }
                ?: throw IOException("当前分支未配置远端跟踪关系，请先设置上游分支")
            val mergeBranch = repository.config.getString("branch", branch, "merge")
                ?.takeIf { it.startsWith(Constants.R_HEADS) }
                ?: throw IOException("当前分支未配置有效的上游分支，请先设置上游分支")

            excludeDist(dir)
            // 兼容此前版本遗留的 Stash 未跟踪文件路径冲突：
            // 从 RainGit 自动备份 Stash 恢复本地文件，并 stage 清除索引中的未合并状态。
            recoverLocalPreferredConflicts(dir, git)
            val before = git.status().call()
            require(before.conflicting.isEmpty()) { "工作区仍有无法自动恢复的冲突：${before.conflicting.sorted().joinToString("、")}" }
            val changedBefore = (before.added + before.changed + before.removed +
                before.modified + before.untracked + before.missing)
                .filterNot { it == "dist" || it.startsWith("dist/") }.distinct()
            require(changedBefore.isNotEmpty()) { "当前没有本地修改可提交" }

            // 先将本地变更完整保存到 Stash，再更新上游。
            // 直接带着已暂存文件执行 merge 会触发 JGit 的
            // Checkout conflict with files，无法进入正常的三方合并。
            val saved = git.stashCreate()
                .setIncludeUntracked(true)
                .setWorkingDirectoryMessage("RainGit pull-before-commit")
                .call() ?: throw IOException("无法暂存本地修改，已停止拉取")
            val stashId = saved.name

            try {
                git.fetch().setRemote(remote).setCredentialsProvider(auth()).call()
                val remoteBranch = mergeBranch.removePrefix(Constants.R_HEADS)
                val trackingRefName = "refs/remotes/$remote/$remoteBranch"
                val trackingRef = repository.findRef(trackingRefName)
                    ?: throw IOException("获取完成，但未找到上游分支 $remote/$remoteBranch")
                val mergeResult = git.merge().include(trackingRef).call()
                when (mergeResult.mergeStatus) {
                    org.eclipse.jgit.api.MergeResult.MergeStatus.ALREADY_UP_TO_DATE,
                    org.eclipse.jgit.api.MergeResult.MergeStatus.FAST_FORWARD,
                    org.eclipse.jgit.api.MergeResult.MergeStatus.MERGED,
                    org.eclipse.jgit.api.MergeResult.MergeStatus.MERGED_NOT_COMMITTED -> Unit
                    org.eclipse.jgit.api.MergeResult.MergeStatus.CONFLICTING ->
                        throw IOException("远端更新与当前分支存在内容冲突，请先解决冲突；本地修改已安全保存在 Stash：$stashId")
                    else -> throw IOException("拉取后合并未成功（${mergeResult.mergeStatus}），本地修改已安全保存在 Stash：$stashId")
                }

                // 上游合并完成后再恢复本地修改，让 JGit 对相同文件执行真正的内容合并。
                try {
                    git.stashApply().setStashRef(stashId).call()
                } catch (applyError: Exception) {
                    // JGit 无法把 Stash 中的未跟踪文件检出到远端刚新增的同名路径。
                    // 按本地优先处理：恢复 Stash 中的本地文件并覆盖远端同路径文件；
                    // 远端其他文件和更新保持不变。
                    val restoredPaths = restoreUntrackedStashCollisions(dir, repository, stashId)
                    if (restoredPaths.isEmpty()) throw applyError
                    val resolve = git.add()
                    restoredPaths.forEach { resolve.addFilepattern(it) }
                    resolve.call()
                }
                val afterApply = git.status().call()
                if (afterApply.conflicting.isNotEmpty()) {
                    throw IOException(
                        "恢复本地修改时发生内容冲突：${afterApply.conflicting.sorted().joinToString("、")}；" +
                            "请解决冲突后提交，本地备份仍保留在 Stash：$stashId"
                    )
                }

                // 将恢复后的本地修改（包括新增、修改和删除）全部加入本次提交。
                val changedAfter = (afterApply.added + afterApply.changed + afterApply.removed +
                    afterApply.modified + afterApply.untracked + afterApply.missing)
                    .filterNot { it == "dist" || it.startsWith("dist/") }.distinct()
                val existingPaths = changedAfter.filter { File(dir, it).exists() }
                val deletedPaths = changedAfter.filterNot { File(dir, it).exists() }
                if (existingPaths.isNotEmpty()) {
                    val add = git.add()
                    existingPaths.forEach { add.addFilepattern(it) }
                    add.call()
                }
                if (deletedPaths.isNotEmpty()) {
                    val update = git.add().setUpdate(true)
                    deletedPaths.forEach { update.addFilepattern(it) }
                    update.call()
                }

                val staged = git.status().call()
                require(staged.conflicting.isEmpty()) { "仍存在未解决的冲突；本地备份保留在 Stash：$stashId" }
                require(staged.added.isNotEmpty() || staged.changed.isNotEmpty() ||
                    staged.removed.isNotEmpty()) { "上游已更新，但恢复后没有可提交的本地修改；备份保留在 Stash：$stashId" }

                val commitSha = git.commit().setMessage(message.trim()).setAuthor(name.trim(), email.trim())
                    .setCommitter(name.trim(), email.trim()).call().name.take(10)

                // 只有提交成功后才删除本次自动备份；失败时 Stash 保留，避免丢失用户修改。
                val stashList = git.stashList().call()
                val stashIndex = stashList.indexOfFirst { it.name == stashId }
                if (stashIndex >= 0) git.stashDrop().setStashRef(stashIndex).call()
                "拉取并合并成功，提交完成 $commitSha"
            } catch (error: Exception) {
                // 不自动清理 Stash。发生网络、合并或恢复错误时，本地修改仍可从这里找回。
                throw IOException("${error.message ?: "拉取再提交失败"}；本地修改备份保留在 Stash：$stashId", error)
            }
        }
    }

    private fun recoverLocalPreferredConflicts(dir: File, git: Git) {
        val repository = git.repository
        val conflicts = git.status().call().conflicting.toMutableSet()
        if (conflicts.isEmpty()) return

        // 只读取本功能创建的自动备份；fullMessage 比 shortMessage 更可靠。
        val stashes = git.stashList().call()
            .filter { it.fullMessage.contains("RainGit pull-before-commit") }
        val restored = mutableSetOf<String>()

        for (stash in stashes) {
            if (conflicts.all { it in restored }) break
            val stashObject = repository.resolve(stash.name) ?: continue
            org.eclipse.jgit.revwalk.RevWalk(repository).use { walk ->
                val stashCommit = walk.parseCommit(stashObject)
                // stash tree 保存已跟踪文件的工作区版本；第三父提交保存未跟踪文件。
                // 先检查第三父提交，再检查 stash tree，均以本地备份覆盖冲突路径。
                val trees = buildList {
                    if (stashCommit.parentCount >= 3) add(walk.parseCommit(stashCommit.getParent(2)).tree)
                    add(stashCommit.tree)
                }
                for (treeId in trees) {
                    if (conflicts.all { it in restored }) break
                    org.eclipse.jgit.treewalk.TreeWalk(repository).use { tree ->
                        tree.addTree(treeId)
                        tree.isRecursive = true
                        while (tree.next()) {
                            val path = tree.pathString
                            if (path !in conflicts || path in restored) continue
                            if (path == "dist" || path.startsWith("dist/")) continue

                            val base = dir.canonicalFile
                            val target = File(base, path).canonicalFile
                            require(target.path.startsWith(base.path + File.separator)) {
                                "Stash 路径越界：$path"
                            }
                            require(!java.nio.file.Files.isSymbolicLink(target.toPath())) {
                                "不能覆盖符号链接：$path"
                            }
                            val parent = requireNotNull(target.parentFile)
                            require(parent.isDirectory || parent.mkdirs()) {
                                "无法创建本地文件目录：$path"
                            }
                            repository.open(tree.getObjectId(0)).openStream().use { input ->
                                java.io.FileOutputStream(target, false).use { output -> input.copyTo(output) }
                            }
                            restored += path
                        }
                    }
                }
            }
            if (restored.isNotEmpty()) {
                val add = git.add()
                restored.forEach { add.addFilepattern(it) }
                add.call()
            }
        }
    }

    private fun restoreUntrackedStashCollisions(
        dir: File,
        repository: org.eclipse.jgit.lib.Repository,
        stashId: String,
        onlyPaths: Set<String>? = null
    ): List<String> {
        val restored = mutableListOf<String>()
        org.eclipse.jgit.revwalk.RevWalk(repository).use { walk ->
            val stashObject = repository.resolve(stashId) ?: return emptyList()
            val stashCommit = walk.parseCommit(stashObject)
            if (stashCommit.parentCount < 3) return emptyList()
            val untrackedCommit = walk.parseCommit(stashCommit.getParent(2))
            val index = repository.readDirCache()
            val base = dir.canonicalFile
            org.eclipse.jgit.treewalk.TreeWalk(repository).use { tree ->
                tree.addTree(untrackedCommit.tree)
                tree.isRecursive = true
                while (tree.next()) {
                    val path = tree.pathString
                    if (path == "dist" || path.startsWith("dist/")) continue
                    if (onlyPaths != null && path !in onlyPaths) continue
                    // 只处理远端已跟踪、且当前路径存在的同名冲突。
                    val current = File(dir, path)
                    if (!current.isFile || index.getEntry(path) == null) continue

                    val target = File(base, path).canonicalFile
                    require(target.path.startsWith(base.path + File.separator)) {
                        "Stash 路径越界：$path"
                    }
                    require(!java.nio.file.Files.isSymbolicLink(target.toPath())) {
                        "不能覆盖符号链接：$path"
                    }
                    val parent = requireNotNull(target.parentFile)
                    require(parent.isDirectory || parent.mkdirs()) {
                        "无法创建本地文件目录：$path"
                    }
                    repository.open(tree.getObjectId(0)).openStream().use { input ->
                        java.io.FileOutputStream(target, false).use { output -> input.copyTo(output) }
                    }
                    restored += path
                }
            }
        }
        return restored
    }

    fun push(dir: File): String = openGit(dir).use { git ->
        val branch = git.repository.fullBranch
        require(branch != null && branch.startsWith(Constants.R_HEADS)) { "请先切换到本地分支" }
        val results = git.push().setRemote("origin").setRefSpecs(org.eclipse.jgit.transport.RefSpec("$branch:$branch"))
            .setCredentialsProvider(auth()).call().toList()
        if (results.isEmpty()) throw IOException("未找到可用 Push Remote")
        val failed = results.flatMap { it.remoteUpdates }
            .filter { it.status != org.eclipse.jgit.transport.RemoteRefUpdate.Status.OK &&
                it.status != org.eclipse.jgit.transport.RemoteRefUpdate.Status.UP_TO_DATE }
        if (failed.isNotEmpty()) throw IOException(failed.joinToString("\n") { "${it.remoteName}: ${it.status} ${it.message.orEmpty()}" })
        git.repository.config.apply {
            val name = branch.removePrefix(Constants.R_HEADS)
            setString("branch", name, "remote", "origin")
            setString("branch", name, "merge", branch)
            save()
        }
        "Push 完成"
    }

    fun stage(dir: File, path: String): Unit = openGit(dir).use { git ->
        excludeDist(dir)
        require(path != "dist" && !path.startsWith("dist/")) { "dist 是下载专用目录，不能暂存" }
        val status = git.status().call()
        val paths = if (path == ".") (status.modified + status.untracked + status.missing + status.conflicting)
            .filterNot { it == "dist" || it.startsWith("dist/") }
            else listOf(path)
        val present = paths.filter { File(dir, it).exists() }
        val missing = paths.filterNot { File(dir, it).exists() }
        if (present.isNotEmpty()) {
            val command = git.add()
            present.forEach { command.addFilepattern(it) }
            command.call()
        }
        if (missing.isNotEmpty()) {
            val command = git.add().setUpdate(true)
            missing.forEach { command.addFilepattern(it) }
            command.call()
        }
    }

    fun unstage(dir: File, path: String): Unit = openGit(dir).use { git ->
        if (git.repository.resolve("HEAD") == null) git.rm().setCached(true).addFilepattern(path).call()
        else git.reset().addPath(path).call()
    }

    fun unstageAll(dir: File): Unit = openGit(dir).use { git ->
        if (git.repository.resolve("HEAD") == null) {
            val index = git.repository.readDirCache()
            val paths = (0 until index.entryCount).map { index.getEntry(it).pathString }
            if (paths.isNotEmpty()) { val command = git.rm().setCached(true); paths.forEach { command.addFilepattern(it) }; command.call() }
        } else git.reset().call()
    }

    fun discard(dir: File, path: String): Unit = openGit(dir).use { git ->
        require(path.isNotBlank() && path != "." && !path.startsWith('/') &&
            path.split('/').none { it == ".." }) { "非法文件路径" }
        val status = git.status().call()
        require(path !in status.untracked && path !in status.conflicting) {
            "新增文件或冲突文件不能直接撤销，请手动处理"
        }
        require(path in status.modified || path in status.missing) { "文件没有可撤销的未暂存修改" }
        git.checkout().addPath(path).call()
    }

    fun createTag(dir: File, tag: String): Unit = openGit(dir).use { git ->
        require(org.eclipse.jgit.lib.Repository.isValidRefName("refs/tags/$tag")) { "标签名称不合法" }
        git.tag().setName(tag).setMessage("Release $tag").call()
    }

    fun pushTags(dir: File): String = openGit(dir).use { git ->
        val results = git.push().setPushTags().setCredentialsProvider(auth()).call()
        val failed = results.flatMap { it.remoteUpdates }.filter {
            it.status != org.eclipse.jgit.transport.RemoteRefUpdate.Status.OK &&
                it.status != org.eclipse.jgit.transport.RemoteRefUpdate.Status.UP_TO_DATE
        }
        if (failed.isNotEmpty()) throw IOException(failed.joinToString("; ") { "${it.remoteName}: ${it.status}" })
        "标签已推送"
    }

    fun commit(dir: File, message: String, name: String, email: String): String = openGit(dir).use { git ->
        require(message.isNotBlank()) { "提交说明不能为空" }
        require(name.isNotBlank() && email.contains('@')) { "请在设置中填写 Git 作者和邮箱" }
        val status = git.status().call()
        require((status.added + status.changed + status.removed).none { it == "dist" || it.startsWith("dist/") }) {
            "dist 中存在已暂存文件，请先取消这些文件的暂存"
        }
        git.commit().setMessage(message.trim()).setAuthor(name.trim(), email.trim())
            .setCommitter(name.trim(), email.trim()).call().name.take(10)
    }

    fun createBranch(dir: File, branch: String): Unit = openGit(dir).use { git ->
        require(org.eclipse.jgit.lib.Repository.isValidRefName("refs/heads/$branch")) { "分支名称不合法" }
        git.branchCreate().setName(branch).call()
    }

    fun checkout(dir: File, branch: String): Unit = openGit(dir).use { git ->
        require(git.status().call().isClean) { "切换分支前请提交修改或保存到 Stash" }
        val locals = git.branchList().call().map { it.name.removePrefix(Constants.R_HEADS) }
        if (branch in locals) git.checkout().setName(branch).call()
        else {
            require(branch.startsWith("origin/")) { "未找到可切换的本地分支" }
            val short = branch.removePrefix("origin/")
            git.checkout().setCreateBranch(true).setName(short).setStartPoint(branch)
                .setUpstreamMode(org.eclipse.jgit.api.CreateBranchCommand.SetupUpstreamMode.TRACK).call()
        }
    }

    fun stash(dir: File): String = openGit(dir).use { git ->
        excludeDist(dir)
        require(git.status().call().untracked.none { it == "dist" || it.startsWith("dist/") }) {
            "仓库忽略规则重新包含了 dist，请先移除针对 dist 的反向规则"
        }
        git.stashCreate().setIncludeUntracked(true).call()?.name?.take(10) ?: "没有可暂存的变更"
    }

    fun applyStash(dir: File): String = openGit(dir).use { git ->
        require(git.status().call().isClean) { "恢复前请提交修改或保存 Stash" }
        git.stashApply().call()?.name?.take(10) ?: "没有 Stash"
    }

    fun diff(dir: File, cached: Boolean): String = openGit(dir).use { git ->
        val out = ByteArrayOutputStream()
        DiffFormatter(out).use { formatter ->
            formatter.setRepository(git.repository)
            formatter.setDetectRenames(true)
            git.diff().setCached(cached).call().forEach { entry ->
                if (out.size() < 600_000) formatter.format(entry)
            }
        }
        out.toString("UTF-8").take(600_000).ifBlank { "暂无 Diff" }
    }

    fun files(dir: File): List<String> {
        val base = dir.canonicalFile
        return base.walkTopDown()
            .onEnter { it.name != ".git" && (it == base || it != File(base, "dist")) && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.length() <= 512L * 1024 }
            .take(1200)
            .map { it.relativeTo(base).invariantSeparatorsPath }
            .sorted().toList()
    }

    fun directories(dir: File): List<String> {
        val base = dir.canonicalFile
        return base.walkTopDown()
            .onEnter { it.name != ".git" && (it == base || it != File(base, "dist")) &&
                !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .filter { it != base && it.isDirectory }
            .take(1200)
            .map { it.relativeTo(base).invariantSeparatorsPath }
            .sorted().toList()
    }

    private fun within(root: File, relative: String): File {
        require(relative.isNotBlank() && !relative.startsWith('/'))
        require(relative.split('/').none { it == ".." || it.equals(".git", true) } && relative != "dist" && !relative.startsWith("dist/")) { "该路径受保护" }
        val base = root.canonicalFile
        val candidate = File(base, relative).canonicalFile
        require(candidate.path.startsWith(base.path + File.separator)) { "非法文件路径" }
        val actual = candidate.relativeTo(base).invariantSeparatorsPath
        require(actual.split('/').none { it.equals(".git", true) } && actual != "dist" && !actual.startsWith("dist/")) { "该路径受保护" }
        require(!java.nio.file.Files.isSymbolicLink(File(base, relative).toPath())) { "不能编辑符号链接" }
        return candidate
    }

    fun read(dir: File, path: String): String {
        val file = within(dir, path)
        require(file.isFile && file.length() <= 512L * 1024) { "文件不存在或超过 512 KB" }
        val bytes = file.readBytes()
        require(bytes.none { it == 0.toByte() }) { "不支持编辑二进制文件" }
        return bytes.toString(Charsets.UTF_8)
    }

    fun write(dir: File, path: String, content: String) {
        require(content.toByteArray(Charsets.UTF_8).size <= 512 * 1024) { "文本文件不能超过 512 KB" }
        val file = within(dir, path)
        require(file.isFile && file.canWrite()) { "文件不可写" }
        file.writeText(content, Charsets.UTF_8)
    }

    fun remoteUrl(dir: File): String = openGit(dir).use { it.repository.config.getString("remote", "origin", "url").orEmpty() }

    fun configureAuthor(dir: File, name: String, email: String): Unit = openGit(dir).use { git ->
        if (name.isNotBlank() && email.contains('@')) git.repository.config.apply {
            setString("user", null, "name", name.trim())
            setString("user", null, "email", email.trim())
            save()
        }
    }

    fun excludeDist(dir: File) {
        if (!isRepo(dir)) return
        openGit(dir).use { git ->
            val exclude = File(git.repository.directory, "info/exclude")
            val parent = requireNotNull(exclude.parentFile) { "Git 排除目录无效" }
            require(parent.isDirectory || parent.mkdirs()) { "无法创建 Git 排除目录" }
            val old = if (exclude.exists()) exclude.readText() else ""
            if (old.lineSequence().none { it.trim() == "/dist/" }) exclude.appendText("\n/dist/\n")
        }
    }

    fun downloadDirectory(dir: File): File {
        require(dir.isDirectory || dir.mkdirs()) { "项目目录不可写" }
        if (isRepo(dir)) {
            openGit(dir).use { git ->
                val index = git.repository.readDirCache()
                require((0 until index.entryCount).none { index.getEntry(it).pathString.let { p -> p == "dist" || p.startsWith("dist/") } }) {
                    "该仓库已跟踪 dist，下载已停止。请先将 dist 从 Git 索引中移除。"
                }
            }
            excludeDist(dir)
        }
        val target = File(dir, "dist")
        require(!java.nio.file.Files.isSymbolicLink(target.toPath())) { "dist 不能是符号链接" }
        require(target.isDirectory || target.mkdirs()) { "无法创建 dist" }
        require(target.canonicalFile.parentFile == dir.canonicalFile) { "dist 路径异常" }
        return target
    }

    fun init(root: File, name: String): File {
        require(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}").matches(name)) { "名称仅支持字母、数字、点、横线和下划线" }
        val dir = File(root, name)
        require(!dir.exists()) { "该目录已存在" }
        Git.init().setDirectory(dir).setInitialBranch("main").call().use { }
        excludeDist(dir)
        return dir
    }

    fun setRemote(dir: File, url: String) = openGit(dir).use { git ->
        require(Regex("https://github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:\\.git)?").matches(url)) { "请填写 GitHub HTTPS 仓库地址" }
        git.repository.config.apply {
            setString("remote", "origin", "url", url)
            setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*")
            save()
        }
    }

    fun merge(dir: File, branch: String): String = openGit(dir).use { git ->
        require(git.status().call().isClean) { "合并前请提交修改或保存 Stash" }
        val ref = git.repository.findRef(branch) ?: throw IOException("分支不存在")
        val result = git.merge().include(ref).call()
        if (!result.mergeStatus.isSuccessful) throw IOException("合并状态：${result.mergeStatus}；请处理冲突后提交，或中止合并")
        "合并完成：$branch"
    }

    fun abortMerge(dir: File): Unit = openGit(dir).use { git ->
        require(git.repository.repositoryState == org.eclipse.jgit.lib.RepositoryState.MERGING ||
            git.repository.repositoryState == org.eclipse.jgit.lib.RepositoryState.MERGING_RESOLVED) { "当前没有进行中的合并" }
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("HEAD").call()
    }

    fun deleteBranch(dir: File, branch: String): Unit = openGit(dir).use { git ->
        require(branch != git.repository.branch) { "不能删除当前分支" }
        require(git.branchList().call().any { it.name == "refs/heads/$branch" }) { "只支持删除本地分支" }
        git.branchDelete().setBranchNames(branch).setForce(false).call()
    }

    fun restoreStash(dir: File, id: String): Unit = openGit(dir).use { git ->
        require(git.status().call().isClean) { "恢复前请提交当前修改或保存 Stash" }
        require(git.stashList().call().any { it.name == id }) { "Stash 不存在" }
        git.stashApply().setStashRef(id).call()
    }

    fun dropStash(dir: File, id: String): Unit = openGit(dir).use { git ->
        val index = git.stashList().call().toList().indexOfFirst { it.name == id }
        require(index >= 0) { "Stash 不存在" }
        git.stashDrop().setStashRef(index).call()
    }

    fun commitDetails(dir: File, id: String): String = openGit(dir).use { git ->
        org.eclipse.jgit.revwalk.RevWalk(git.repository).use { walk ->
            val commit = walk.parseCommit(git.repository.resolve(id) ?: throw IOException("提交不存在"))
            val output = ByteArrayOutputStream()
            DiffFormatter(output).use { formatter ->
                formatter.setRepository(git.repository)
                val newTree = org.eclipse.jgit.treewalk.CanonicalTreeParser()
                git.repository.newObjectReader().use { reader ->
                    newTree.reset(reader, commit.tree)
                    val oldTree: org.eclipse.jgit.treewalk.AbstractTreeIterator = if (commit.parentCount == 0) {
                        org.eclipse.jgit.treewalk.EmptyTreeIterator()
                    } else org.eclipse.jgit.treewalk.CanonicalTreeParser().apply { reset(reader, walk.parseCommit(commit.getParent(0)).tree) }
                    formatter.scan(oldTree, newTree).forEach { if (output.size() < 600_000) formatter.format(it) }
                }
            }
            "${commit.name}\n${commit.authorIdent.name} <${commit.authorIdent.emailAddress}>\n\n${commit.fullMessage}\n\n${output.toString("UTF-8").take(600_000)}"
        }
    }

    fun createDirectory(dir: File, path: String) {
        val relative = path.trim().trimEnd('/')
        require(relative.isNotBlank() && relative != ".") { "请输入文件夹名称" }
        val target = within(dir, relative)
        require(!target.exists()) { "文件夹已存在" }
        require(target.mkdirs()) { "无法创建文件夹" }
        val marker = File(target, ".gitkeep")
        if (!marker.createNewFile()) {
            target.delete()
            throw IOException("无法创建 .gitkeep 文件")
        }
    }

    fun createFile(dir: File, path: String) {
        val target = within(dir, path.trim())
        require(!target.exists()) { "文件已存在" }
        val parent = requireNotNull(target.parentFile) { "目标目录无效" }
        require(parent.isDirectory || parent.mkdirs()) { "无法创建目录" }
        require(target.createNewFile()) { "无法创建文件" }
    }

    fun renameFile(dir: File, path: String, destination: String) {
        val old = within(dir, path)
        val target = within(dir, destination.trim())
        require(old.isFile && !target.exists()) { "原文件不存在或目标已存在" }
        val parent = requireNotNull(target.parentFile) { "目标目录无效" }
        require(parent.isDirectory || parent.mkdirs()) { "无法创建目录" }
        require(old.renameTo(target)) { "重命名失败" }
    }

    fun deleteFile(dir: File, path: String) {
        val target = within(dir, path)
        require(target.isFile && target.delete()) { "无法删除文件" }
    }
}
