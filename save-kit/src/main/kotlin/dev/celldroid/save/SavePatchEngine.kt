package dev.celldroid.save

import java.io.*
import java.nio.charset.Charset
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.*
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class SavePatchUnsupportedReason { MICROPYTHON_V1 }
enum class SavePatchLanguage { BSD, SW, INFO, PYTHON }
data class SavePatchOption(val hex: String, val label: String)
data class SavePatchEntry(val name: String, val targetFile: String, val group: String?, val required: Boolean,
    val language: SavePatchLanguage, val littleEndian: Boolean, val commands: List<String>,
    val unsupportedReason: SavePatchUnsupportedReason? = null)
data class SavePatch(val headers: List<String>, val entries: List<SavePatchEntry>,
                     val options: Map<String,List<SavePatchOption>>)
data class SavePatchDiff(val offset: Long, val before: ByteArray, val after: ByteArray, val targetFile: String)
data class SavePatchDryRunResult(val diffs: List<SavePatchDiff>, val changedBytes: Long,
                                 val unsupportedEntries: List<SavePatchEntry>, val planSha256: String = "")
class SavePatchHostVars(val accountId: ByteArray? = null, val psid: ByteArray? = null, val username: ByteArray? = null) {
    fun clear() { listOfNotNull(accountId, psid, username).forEach { it.fill(0) } }
    override fun toString() = "SavePatchHostVars(<redacted>)"
}
data class SavePatchPlan(val patch: SavePatch, val selected: Set<String>,
    val platform: SavePlatform = SavePlatform.CONSOLE, val choices: Map<String,String> = emptyMap(),
    val host: SavePatchHostVars = SavePatchHostVars(), val maxInstructions: Int = 1000000,
    val timeoutMillis: Long = 10000)

private const val MAX = 64 shl 20
private fun String.unhex(): ByteArray {
    val s = filterNot(Char::isWhitespace).removePrefix("0x")
    checkSave(s.isNotEmpty() && s.length%2 == 0)
    return ByteArray(s.length/2) { i ->
        ((s[2*i].digitToInt(16) shl 4) or s[2*i+1].digitToInt(16)).toByte()
    }
}
private class Budget(val plan: SavePatchPlan, val cancel: SaveCancellationToken?) {
    private val start = System.nanoTime()
    private var left = plan.maxInstructions
    fun tick(cost: Int = 1) {
        cancel?.check()
        checkSave(left >= cost && (System.nanoTime()-start)/1000000 < plan.timeoutMillis, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        left -= cost
    }
}

object SavePatchEngine {
    fun parse(raw: ByteArray): SavePatch = io {
        checkSave(raw.size <= 1048576, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val text = try { raw.decodeToString(throwOnInvalidSequence = true) }
            catch (_: java.nio.charset.CharacterCodingException) { raw.toString(Charset.forName("windows-1252")) }
        val headers = mutableListOf<String>()
        val entries = mutableListOf<SavePatchEntry>()
        val options = mutableMapOf<String,MutableList<SavePatchOption>>()
        var target = ""
        var group: String? = null
        var le = false
        var default = SavePatchLanguage.SW
        var commands: MutableList<String>? = null
        for (line in text.removePrefix("\uFEFF").lineSequence().map { it.trim() }) {
            when {
                line.isEmpty() -> continue
                line.startsWith(';') -> headers.add(line.drop(1))
                line.startsWith(':') -> {
                    target = line.drop(1).trim()
                    SavePathSafety.validateRelative(target)
                    checkSave(target.length <= 1024)
                    commands = null
                }
                line.startsWith('{') && line.contains("{/") -> {
                    val tag = line.substringAfter('{').substringBefore('}')
                    checkSave(tag.isNotBlank() && tag.length <= 64 && line.endsWith("{/$tag}"))
                    for (item in line.substringAfter('}').substringBefore("{/").split(';','|')) {
                        val value = item.substringBefore('=').trim()
                        value.unhex()
                        checkSave('=' in item)
                        options.getOrPut(tag) { mutableListOf() }.add(SavePatchOption(value,item.substringAfter('=')))
                    }
                }
                line.startsWith('[') && line.endsWith(']') -> {
                    val body = line.drop(1).dropLast(1)
                    val trimmedBody = body.trim()
                    val (kind, name) = when {
                        ':' in body -> body.substringBefore(':').trim().uppercase() to body.substringAfter(':').trim()
                        trimmedBody.equals("PYTHON", true) || trimmedBody.startsWith("PYTHON ", true) ||
                            trimmedBody.startsWith("PYTHON\t", true) ->
                            "PYTHON" to trimmedBody.drop(6).trim().ifEmpty { "PYTHON" }
                        trimmedBody.equals("BE", true) || trimmedBody.equals("LE", true) ->
                            trimmedBody.uppercase() to ""
                        else -> "" to trimmedBody
                    }
                    commands = null
                    when (kind) {
                        "GROUP" -> group = name.takeUnless { it == "\\" }
                        "DEFAULT" -> when (name.uppercase()) {
                            "BSD","SW" -> default = SavePatchLanguage.valueOf(name.uppercase())
                            "BE","LE" -> le = name.equals("LE",true)
                            else -> headers.add(body)
                        }
                        "BE","LE" -> le = kind == "LE"
                        else -> {
                            val lang = if (kind.isEmpty()) default else SavePatchLanguage.valueOf(kind)
                            commands = mutableListOf()
                            entries.add(SavePatchEntry(name,target,group,name.contains("(Required)",true),lang,le,
                                commands, if (lang == SavePatchLanguage.PYTHON) SavePatchUnsupportedReason.MICROPYTHON_V1 else null))
                        }
                    }
                }
                else -> (commands ?: throw SaveKitException(SaveErrorCode.INVALID_FORMAT)).add(line)
            }
        }
        SavePatch(headers,entries,options)
    }

    private fun matches(glob: String, name: String): Boolean {
        var i = 0
        var j = 0
        var star = -1
        var back = 0
        while (j < name.length) {
            when {
                i < glob.length && glob[i] == '*' -> { star = i++; back = j }
                i < glob.length && (glob[i] == name[j] || glob[i] == '?' && name[j] != '/') -> { i++; j++ }
                star >= 0 && name[back] != '/' -> { i = star+1; j = ++back }
                else -> return false
            }
        }
        return glob.drop(i).all { it == '*' }
    }

    fun previewPatch(sourceDir: File, plan: SavePatchPlan, limit: Int = 100, offset: Long = 0,
                     cancel: SaveCancellationToken? = null) = io { run(sourceDir,null,plan,limit,offset,cancel) }
    fun applyPatchToCopy(sourceDir: File, destDir: File, plan: SavePatchPlan,
                         cancel: SaveCancellationToken? = null) = io { run(sourceDir,destDir,plan,100,0,cancel) }

    fun applyVerifiedPatchToCopy(sourceDir: File, destDir: File, plan: SavePatchPlan,
                                 expectedSha256: String, cancel: SaveCancellationToken? = null) = io {
        run(sourceDir, destDir, plan, 100, 0, cancel, expectedSha256)
    }

    private fun run(src: File, dest: File?, plan: SavePatchPlan, limit: Int, offset: Long,
                    cancel: SaveCancellationToken?, expectedSha256: String? = null): SavePatchDryRunResult {
        checkSave(limit in 0..4096 && offset >= 0)
        val budget = Budget(plan,cancel)
        budget.tick()
        val root = SavePathSafety.checked(src)
        checkSave(src.isDirectory)
        val entries = plan.patch.entries.filter { it.required || it.name in plan.selected }
        checkSave(entries.isNotEmpty() && entries.map { it.name }.toSet().containsAll(plan.selected))
        val unsupported = entries.filter { it.unsupportedReason != null }
        if (unsupported.isNotEmpty()) {
            checkSave(dest == null,SaveErrorCode.UNSUPPORTED_FORMAT)
            return SavePatchDryRunResult(emptyList(),0,unsupported)
        }
        val files = linkedMapOf<String, File>()
        val dirs = mutableListOf<String>()
        val identities = mutableMapOf<String,SaveFileIdentity>()
        Files.walk(root,64).use { stream ->
            stream.forEach { p ->
                budget.tick()
                SavePathSafety.checked(p.toFile())
                if (p != root) {
                    val name = root.relativize(p).joinToString("/")
                    SavePathSafety.validateRelative(name)
                    checkSave(files.size + dirs.size < 16384 && p.nameCount-root.nameCount < 64,SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    if (Files.isDirectory(p)) dirs.add(name) else {
                        identities[name] = SaveFileIdentity.read(p.toFile())
                        files[name] = p.toFile()
                    }
                }
            }
        }
        val work = mutableMapOf<String,ByteArray>()
        var total = 0L
        fun load(file: File): ByteArray {
            val size = SaveFileIdentity.read(file).sizeBytes
            checkSave(size <= MAX,SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            return ByteArray(size.toInt()).also { data ->
                DataInputStream(Files.newInputStream(file.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)).use {
                    it.readFully(data)
                    checkSave(it.read() == -1)
                }
            }
        }
        for (entry in entries) {
            if (entry.language == SavePatchLanguage.INFO) continue
            SavePathSafety.validateRelative(entry.targetFile)
            var expanded = 0L
            val lines = entry.commands.map { line ->
                var s = line
                for ((tag,opts) in plan.patch.options) {
                    budget.tick()
                    if ("{$tag}" in s) {
                        val choice = plan.choices[tag]
                        checkSave(choice != null && opts.any { it.hex == choice }, SaveErrorCode.INVALID_INPUT)
                        checkSave(choice!!.length.toLong()*s.count { it == '{' } <= 1048576,SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                        s = s.replace("{$tag}",choice)
                    }
                }
                expanded += s.length
                checkSave(expanded <= 4194304,SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                budget.tick(1+s.length/64)
                s
            }
            var found = false
            for ((name,file) in files) {
                budget.tick()
                if (!matches(entry.targetFile,name)) continue
                found = true
                val old = work[name] ?: load(file).also { total += it.size }
                checkSave(total <= MAX, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                val result = Machine(old,budget,entry.littleEndian).execute(lines,entry.language)
                total += result.size-old.size
                checkSave(total <= MAX,SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                work[name] = result
            }
            checkSave(found,SaveErrorCode.INVALID_INPUT)
        }
        var changed = 0L
        var index = 0L
        val diffs = mutableListOf<SavePatchDiff>()
        // A identidade independe da paginação dos trechos exibidos.
        val digest = MessageDigest.getInstance("SHA-256")
        fun include(bytes: ByteArray) {
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        fun includeText(value: String) = include(value.toByteArray())
        includeText(root.toString())
        includeText(plan.platform.name)
        includeText(plan.maxInstructions.toString())
        includeText(plan.timeoutMillis.toString())
        fun includeList(values: List<String>) {
            includeText(values.size.toString())
            values.forEach(::includeText)
        }
        includeList(plan.patch.headers)
        includeText(plan.patch.entries.size.toString())
        for (entry in plan.patch.entries) {
            includeText(entry.name)
            includeText(entry.targetFile)
            includeText((entry.group != null).toString())
            includeText(entry.group.orEmpty())
            includeText(entry.required.toString())
            includeText(entry.language.name)
            includeText(entry.littleEndian.toString())
            includeText(entry.unsupportedReason?.name.orEmpty())
            includeList(entry.commands)
        }
        includeText(plan.patch.options.size.toString())
        for ((tag, options) in plan.patch.options) {
            includeText(tag)
            includeText(options.size.toString())
            for (option in options) {
                includeText(option.hex)
                includeText(option.label)
            }
        }
        includeText(plan.selected.size.toString())
        plan.selected.sorted().forEach(::includeText)
        includeText(plan.choices.size.toString())
        plan.choices.toSortedMap().forEach { (key, value) -> includeText(key); includeText(value) }
        val contentHash = MessageDigest.getInstance("SHA-256")
        for ((name,data) in work.toSortedMap()) {
            val before = load(files.getValue(name))
            includeText(name)
            includeText(before.size.toString())
            include(contentHash.digest(before))
            includeText(data.size.toString())
            include(contentHash.digest(data))
            var i = 0
            while (i < maxOf(before.size,data.size)) {
                if (i%4096 == 0) budget.tick()
                if (before.getOrNull(i) == data.getOrNull(i)) { i++; continue }
                val start = i
                while (i-start < 256 && before.getOrNull(i) != data.getOrNull(i)) i++
                changed += i-start
                fun slice(a: ByteArray) = a.copyOfRange(minOf(start,a.size),minOf(i,a.size))
                if (index++ >= offset && diffs.size < limit) diffs.add(SavePatchDiff(start.toLong(),slice(before),slice(data),name))
            }
        }
        budget.tick()
        val planSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        checkSave(expectedSha256 == null || planSha256 == expectedSha256, SaveErrorCode.FILE_IDENTITY_MISMATCH)
        fun verifySources() {
            for ((name,file) in files) {
                budget.tick()
                checkSave(identities[name] == SaveFileIdentity.read(file),SaveErrorCode.FILE_IDENTITY_MISMATCH)
            }
        }
        verifySources()
        if (dest != null) {
            val path = SavePathSafety.checked(dest)
            checkSave(!path.startsWith(root),SaveErrorCode.PATH_TRAVERSAL)
            checkSave(!Files.exists(path,java.nio.file.LinkOption.NOFOLLOW_LINKS),SaveErrorCode.FILE_EXISTS)
            val staging = Files.createTempDirectory(path.parent,".patch-")
            try {
                dirs.forEach { Files.createDirectory(SavePathSafety.resolve(staging.toFile(),it).toPath()) }
                for ((name,file) in files) {
                    budget.tick()
                    createNew(SavePathSafety.resolve(staging.toFile(),name)) { out ->
                        val data = work[name]
                        if (data != null) out.write(data)
                        else Files.newInputStream(file.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS).use { input ->
                            val buf = ByteArray(65536)
                            while (true) {
                                budget.tick()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf,0,n)
                            }
                        }
                    }
                }
                verifySources()
                budget.tick()
                Files.move(staging,path)
            } catch (e: Throwable) {
                try {
                    Files.walk(staging).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                    }
                } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
                throw e
            }
        }
        return SavePatchDryRunResult(diffs,changed,unsupported,planSha256)
    }
}

private class Machine(private var data: ByteArray, val budget: Budget, val le: Boolean) {
    private var pointer = 0L
    private var start = 0L
    private var end = data.size.toLong()
    private val vars = mutableMapOf<String,ByteArray>()
    private fun read(at: Long, n: Long): ByteArray {
        bounds(at,n,data.size.toLong())
        budget.tick(1+n.toInt()/1024)
        return data.copyOfRange(at.toInt(),(at+n).toInt())
    }
    private fun write(at: Long, bytes: ByteArray) {
        bounds(at,bytes.size.toLong(),data.size.toLong())
        budget.tick(1+bytes.size/1024)
        bytes.copyInto(data,at.toInt())
    }
    private fun num(at: Long, width: Int, little: Boolean = le): Long {
        val b = read(at,width.toLong())
        if (little) b.reverse()
        return b.fold(0L) { acc,v -> (acc shl 8) or (v.toLong() and 255) }
    }
    private fun pack(v: Long, width: Int, little: Boolean = le) =
        ByteArray(width) { (v ushr (8 * if (little) it else width-1-it)).toByte() }

    private fun search(pattern: ByteArray, from: Long, reverse: Boolean = false, times: Int = 1) {
        bounds(from,0,data.size.toLong())
        checkSave(pattern.isNotEmpty() && times > 0)
        var remaining = times
        val last = data.size-pattern.size
        val range = if (reverse) minOf(from.toInt(),last) downTo 0 else from.toInt()..last
        outer@ for (i in range) {
            if (i%1024 == 0) budget.tick()
            if (data[i] != pattern[0]) continue
            if (pattern.size > 32) budget.tick()
            for (j in 1 until pattern.size) {
                if (j%256 == 0) budget.tick()
                if (data[i+j] != pattern[j]) continue@outer
            }
            if (--remaining == 0) { pointer = i.toLong(); return }
        }
        throw SaveKitException(SaveErrorCode.INVALID_INPUT)
    }

    fun execute(lines: List<String>, lang: SavePatchLanguage): ByteArray = io {
        when (lang) {
            SavePatchLanguage.SW -> sw(lines)
            SavePatchLanguage.BSD -> for (line in lines) { budget.tick(); bsd(line) }
            else -> throw SaveKitException(SaveErrorCode.UNSUPPORTED_FORMAT)
        }
        data
    }

    private fun sw(lines: List<String>) {
        var pc = 0
        fun next(): String {
            budget.tick()
            checkSave(pc < lines.size)
            val s = lines[pc++].filterNot(Char::isWhitespace)
            checkSave(s.length == 16 && s.all { it.digitToIntOrNull(16) != null })
            return s
        }
        fun block(n: Long, first: String = ""): ByteArray {
            checkSave(n in 1..MAX.toLong(), SaveErrorCode.SIZE_LIMIT_EXCEEDED)
            val s = StringBuilder(first)
            while (s.length < n*2) s.append(next())
            return s.substring(0,n.toInt()*2).unhex()
        }
        while (pc < lines.size) {
            val s = next()
            val op = s[0].digitToInt(16)
            val mode = s[1].digitToInt(16)
            val base = if (mode >= 8) pointer else 0L
            val at = base + s.substring(2,8).toLong(16)
            val x = s.substring(8).toLong(16)
            val width = 1 shl (mode and 3)
            val count = s.substring(2,4).toInt(16).coerceAtLeast(1)
            val len = s.substring(4,8).toLong(16)
            when (op) {
                in 0..2 -> write(at,pack(x,1 shl op))
                3 -> write(at,pack(num(at,width) + if (mode and 4 == 0) x else -x,width))
                4 -> {
                    val r = next()
                    checkSave(r[0] == '4')
                    val step = r.substring(4,8).toLong(16)
                    val inc = r.substring(8).toLong(16)
                    repeat(r.substring(1,4).toInt(16)) { write(at+step*it,pack(x+inc*it,width)) }
                }
                5 -> {
                    val r = next()
                    checkSave(r[0] == '5')
                    write(r.substring(2,8).toLong(16) + if (r[1]=='8') pointer else 0L,read(at,x))
                }
                6 -> write(at,pack(x,width,!le))
                7 -> {
                    val value = num(at,width)
                    if (if (mode and 4 == 0) value < x else value > x) write(at,pack(x,width))
                }
                8,11 -> search(block(len,s.substring(8)),if (op == 11 && mode == 0) data.size.toLong() else base,op == 11,count)
                9 -> {
                    pointer = when (mode) {
                        0,1 -> num(x,4,mode == 1)
                        2 -> pointer+x
                        3 -> pointer-x
                        4 -> data.size-x
                        5 -> x
                        else -> throw SaveKitException(SaveErrorCode.UNSUPPORTED_FORMAT)
                    }
                    bounds(pointer,0,data.size.toLong())
                }
                10 -> write(at,block(x))
                12 -> {
                    val source = base+x
                    val back = mode and 4 != 0
                    search(read(source,len),if (back) source-1 else source+1,back,count)
                }
                13 -> {
                    val z = s[10].digitToInt(16)
                    checkSave(z in 0..2)
                    val a = num(at,if (z == 1) 1 else 2,z == 2)
                    val b = x and 65535
                    val ok = when (s[11]) {
                        '0' -> a == b
                        '1' -> a != b
                        '2' -> a > b
                        '3' -> a < b
                        else -> throw SaveKitException(SaveErrorCode.INVALID_FORMAT)
                    }
                    if (!ok) pc += s.substring(8,10).toInt(16)
                }
                else -> throw SaveKitException(SaveErrorCode.UNSUPPORTED_FORMAT)
            }
        }
    }

    private fun addr(text: String): Long {
        val s = text.trim().lowercase()
        val i = s.indexOfAny(charArrayOf('+','-'))
        val base = when (val key = if (i < 0) s else s.take(i).trim()) {
            "pointer","next" -> pointer
            "eof","end_pointer" -> data.size.toLong()-1
            else -> key.removePrefix("0x").toLong(16)
        }
        checkSave(base in 0..Int.MAX_VALUE.toLong(),SaveErrorCode.OUT_OF_BOUNDS)
        if (i < 0) return base
        val delta = s.drop(i+1).trim().removePrefix("0x").toLong(16)
        checkSave(delta in 0..Int.MAX_VALUE.toLong(),SaveErrorCode.OUT_OF_BOUNDS)
        return if (s[i] == '+') base+delta else base-delta
    }
    private fun value(text: String): ByteArray {
        val s = text.trim()
        val key = s.removeSurrounding("[","]").lowercase()
        val host = budget.plan.host
        return when (key) {
            "host_account_id" -> host.accountId
            "host_psid" -> host.psid
            "host_username" -> host.username
            else -> vars[key] ?: if (s.startsWith('"') && s.endsWith('"')) s.removeSurrounding("\"").encodeToByteArray()
                else s.unhex()
        } ?: throw SaveKitException(SaveErrorCode.MISSING_KEY)
    }
    private fun replaceRange(bytes: ByteArray) {
        bounds(start,end-start,data.size.toLong())
        val size = data.size-(end-start)+bytes.size
        checkSave(size <= MAX,SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        budget.tick(1+size.toInt()/1024)
        val out = ByteArray(size.toInt())
        data.copyInto(out,0,0,start.toInt())
        bytes.copyInto(out,start.toInt())
        data.copyInto(out,start.toInt()+bytes.size,end.toInt())
        data = out
        start = 0
        end = size
    }
    private fun zlib(inflate: Boolean) {
        val input = read(start,end-start)
        val output = ByteArrayOutputStream()
        if (inflate) {
            InflaterInputStream(input.inputStream()).use { stream ->
                val buf = ByteArray(65536)
                while (true) {
                    budget.tick()
                    val n = stream.read(buf)
                    if (n < 0) break
                    checkSave(output.size()+n <= MAX,SaveErrorCode.ZIP_BOMB)
                    output.write(buf,0,n)
                }
            }
        } else DeflaterOutputStream(output).use { stream ->
            var at = 0
            while (at < input.size) {
                budget.tick()
                val n = minOf(65536,input.size-at)
                stream.write(input,at,n)
                at += n
            }
        }
        replaceRange(output.toByteArray())
    }
    private fun bsd(line: String) {
        if (line.startsWith("endian_swap(",true) && line.endsWith(')')) {
            bsd("endian_swap " + line.substringAfter('(').dropLast(1))
            return
        }
        val cmd = line.substringBefore(' ').lowercase()
        val args = line.substringAfter(' ',"").trim()
        val left = args.substringBefore(':').trim().lowercase()
        val right = args.substringAfter(':',"").trim()
        when (cmd) {
            "search" -> {
                val next = args.startsWith("next ",ignoreCase=true)
                val term = if (next) args.drop(5) else args
                val occurrence = term.substringAfterLast(':',"").toIntOrNull()
                search(value(if (occurrence == null) term else term.substringBeforeLast(':')),
                    if (next) pointer+1 else start,times=occurrence ?: 1)
            }
            "write" -> {
                val at = if (left.startsWith("next ")) pointer+addr(left.drop(5)) else addr(left.removePrefix("at "))
                write(at,value(right))
            }
            "copy" -> {
                val parts = args.split(',',' ',':').filter { it.isNotBlank() }
                checkSave(parts.size == 3)
                write(addr(parts[1]),read(addr(parts[0]),addr(parts[2])))
            }
            "set" -> when (left) {
                "pointer" -> { pointer = addr(right); bounds(pointer,0,data.size.toLong()) }
                "range" -> {
                    checkSave(',' in right)
                    start = addr(right.substringBefore(','))
                    end = addr(right.substringAfter(','))+1
                    bounds(start,end-start,data.size.toLong())
                }
                else -> {
                    val name = left.removeSurrounding("[","]")
                    checkSave(name.isNotEmpty())
                    val func = right.substringBefore('(').lowercase()
                    val param = right.substringAfter('(',"").removeSuffix(")")
                    val result = when {
                        func == "read" -> read(addr(param.substringBefore(',')),addr(param.substringAfter(',')))
                        func in hashes -> checksum(func,read(start,end-start),if (param.isBlank()) null else value(param))
                        else -> value(right)
                    }
                    checkSave(result.size <= 1048576 && vars.size < 4096,SaveErrorCode.SIZE_LIMIT_EXCEEDED)
                    budget.tick(1+result.size/32)
                    vars[name] = result
                }
            }
            "insert","delete" -> {
                checkSave(budget.plan.platform != SavePlatform.CLASSIC_1,SaveErrorCode.UNSUPPORTED_FORMAT)
                start = addr(left.removePrefix("at "))
                end = start + if (cmd == "delete") addr(right) else 0
                replaceRange(if (cmd == "delete") byteArrayOf() else value(right))
            }
            "endian_swap" -> {
                val width = args.removeSurrounding("(",")").toInt()
                checkSave(width == 2 || width == 4 || width == 8)
                val buf = read(start,end-start)
                checkSave(buf.size%width == 0)
                for (i in buf.indices step width) {
                    if (i%65536 == 0) budget.tick()
                    buf.reverse(i,i+width)
                }
                write(start,buf)
            }
            "compress","decompress" -> {
                checkSave(args.lowercase() in listOf("","zlib","zlib()"),SaveErrorCode.UNSUPPORTED_FORMAT)
                zlib(cmd == "decompress")
            }
            "encrypt","decrypt" -> {
                val name = args.substringBefore('(').lowercase()
                val transform = when (name) {
                    "aes_ecb" -> "AES/ECB/NoPadding"
                    "aes_cbc" -> "AES/CBC/NoPadding"
                    "aes_ctr" -> "AES/CTR/NoPadding"
                    "des3" -> "DESede/ECB/NoPadding"
                    "blowfish" -> "Blowfish/ECB/NoPadding"
                    else -> throw SaveKitException(SaveErrorCode.UNSUPPORTED_FORMAT)
                }
                val parts = args.substringAfter('(').removeSuffix(")").split(',')
                checkSave(parts.size == if (transform.contains("/ECB/")) 1 else 2)
                try {
                    val cipher = Cipher.getInstance(transform)
                    val key = SecretKeySpec(value(parts[0]),transform.substringBefore('/'))
                    val mode = if (cmd == "encrypt") Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
                    if (parts.size == 1) cipher.init(mode,key) else cipher.init(mode,key,IvParameterSpec(value(parts[1])))
                    write(start,cipher.doFinal(read(start,end-start)))
                } catch (e: java.security.GeneralSecurityException) {
                    throw SaveKitException(SaveErrorCode.INVALID_INPUT,cause=e)
                }
            }
            else -> throw SaveKitException(SaveErrorCode.UNSUPPORTED_FORMAT)
        }
    }

    private val hashes = setOf("crc16","crc32","crc32big","crc64_iso","crc64_ecma","md5","sha1","sha256",
        "hmac_sha1","hmac_sha256","adler16","adler32","fletcher16","fletcher32","murmur3_32","fnv1",
        "djb2","sdbm","jenkins_oaat","add","wadd","wadd_le","dwadd","dwadd_le","qwadd","wsub","xor")
    private fun checksum(name: String, bytes: ByteArray, key: ByteArray?): ByteArray {
        if (name in listOf("md5","sha1","sha256")) return MessageDigest.getInstance(name.uppercase()).digest(bytes)
        if (name.startsWith("hmac_")) {
            val algorithm = if (name == "hmac_sha1") "HmacSHA1" else "HmacSHA256"
            checkSave(key != null && key.isNotEmpty(),SaveErrorCode.MISSING_KEY)
            return Mac.getInstance(algorithm).apply { init(SecretKeySpec(key,algorithm)) }.doFinal(bytes)
        }
        if (name == "crc32" || name == "adler32") {
            val sum: Checksum = if (name == "crc32") CRC32() else Adler32()
            sum.update(bytes,0,bytes.size)
            return pack(sum.value,4)
        }
        val width = when (name) {
            "wadd","wadd_le","wsub","fletcher32" -> 2
            "dwadd","dwadd_le","murmur3_32" -> 4
            "qwadd" -> 8
            else -> 1
        }
        checkSave(name == "murmur3_32" || bytes.size%width == 0)
        val little = name.endsWith("_le") || name == "murmur3_32"
        var a = when (name) {
            "fnv1" -> 2166136261L
            "djb2" -> 5381L
            "crc64_iso","crc32big" -> -1L
            "adler16" -> 1L
            else -> 0L
        }
        var b = 0L
        var h = 0
        for (i in bytes.indices step width) {
            if (i%8192 == 0) budget.tick()
            var v = 0L
            val n = minOf(bytes.size-i,width)
            for (j in 0 until n) v = (v shl 8) or (bytes[i+if (little) n-j-1 else j].toLong() and 255)
            when (name) {
                "crc16","crc64_iso" -> {
                    val poly = if (name == "crc16") 0xa001L else 0xd800000000000000uL.toLong()
                    a = a xor v
                    repeat(8) { a = (a ushr 1) xor if (a and 1L != 0L) poly else 0L }
                }
                "crc64_ecma","crc32big" -> {
                    val bits = if (name == "crc32big") 32 else 64
                    val poly = if (bits == 32) 0x04c11db7L else 0x42f0e1eba9ea3693L
                    a = a xor (v shl (bits-8))
                    repeat(8) { a = (a shl 1) xor if (a and (1L shl (bits-1)) != 0L) poly else 0L }
                }
                "adler16","fletcher16","fletcher32" -> {
                    val mod = if (name == "adler16") 251 else if (width == 2) 65535 else 255
                    a = (a+v)%mod
                    b = (b+a)%mod
                }
                "fnv1" -> a = (a*16777619) xor v
                "djb2" -> a = a*33+v
                "sdbm" -> a = a*65599+v
                "jenkins_oaat" -> { h += v.toInt(); h += h shl 10; h = h xor (h ushr 6) }
                "murmur3_32" -> {
                    h = h xor ((v.toInt()*0xcc9e2d51.toInt()).rotateLeft(15)*0x1b873593)
                    if (n == 4) h = h.rotateLeft(13)*5+0xe6546b64.toInt()
                }
                "wsub" -> a -= v
                "xor" -> a = a xor v
                else -> a += v
            }
        }
        return when (name) {
            "jenkins_oaat" -> {
                h += h shl 3
                h = h xor (h ushr 11)
                pack((h+(h shl 15)).toLong(),4)
            }
            "murmur3_32" -> {
                h = h xor bytes.size
                h = (h xor (h ushr 16))*0x85ebca6b.toInt()
                h = (h xor (h ushr 13))*0xc2b2ae35.toInt()
                pack((h xor (h ushr 16)).toLong(),4)
            }
            "adler16","fletcher16","fletcher32" -> pack((b shl (width*8)) or a,width*2)
            "crc64_iso","crc32big" -> pack(a.inv(),if (name == "crc32big") 4 else 8)
            "crc64_ecma","qwadd" -> pack(a,8)
            "crc16" -> pack(a,2)
            else -> pack(a,4)
        }
    }
}
