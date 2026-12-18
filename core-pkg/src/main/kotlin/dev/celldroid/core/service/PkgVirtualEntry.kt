package dev.celldroid.core.service

import java.io.File

/**
 * Entrada virtual para empacotar direto em streaming, sem montar uma pasta temporária.
 *
 * [path] é relativo à raiz do pacote, com `/` como separador (ex.: `PARAM.SFO`,
 * `USRDIR/EBOOT.BIN` ou, no Caminho Customizado, `dev_hdd0/theme/x.p3t`). Um prefixo `../../`
 * é aceito e removido. [flags] nulo = detecção automática (diretório, arquivo comum ou SELF/EDAT).
 */
sealed class PkgVirtualEntry(open val path: String, open val flags: Int? = null) {
    /** Diretório (pastas pais ausentes de qualquer entrada são criadas automaticamente). */
    data class Directory(override val path: String, override val flags: Int? = null) : PkgVirtualEntry(path, flags)

    /** Conteúdo lido de um arquivo existente, em streaming, no momento da gravação. */
    data class FromFile(override val path: String, val file: File, override val flags: Int? = null) : PkgVirtualEntry(path, flags)

    /** Conteúdo em memória (ex.: `PARAM.SFO` gerado, arquivo de configuração, atalho). */
    class FromBytes(override val path: String, val bytes: ByteArray, override val flags: Int? = null) : PkgVirtualEntry(path, flags) {
        override fun equals(other: Any?): Boolean =
            other is FromBytes && other.path == path && other.flags == flags && other.bytes.contentEquals(bytes)

        override fun hashCode(): Int = (path.hashCode() * 31 + (flags ?: 0)) * 31 + bytes.contentHashCode()

        override fun toString(): String = "FromBytes(path=$path, ${bytes.size} bytes, flags=$flags)"
    }

    /** Tamanho dos dados (0 para diretórios). */
    val size: Long
        get() = when (this) {
            is Directory -> 0L
            is FromFile -> file.length()
            is FromBytes -> bytes.size.toLong()
        }

    companion object {
        /**
         * Normaliza [raw] para o formato canônico (`a/b/c`): separadores `/`, sem `../../` nem `./`
         * iniciais e sem `/` nas pontas. Rejeita vazio, caractere nulo, segmentos `.`/`..` e
         * caminhos absolutos ([PkgPathTraversalException]).
         */
        fun normalizePath(raw: String): String {
            val mapped = PkgPaths.mapItemPath(raw.trim())
            val segments = mapped.split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
                throw PkgPathTraversalException("Caminho de entrada inválido: $raw")
            }
            return mapped
        }

        /** Entradas de uma pasta inteira (recursiva, ordem determinística), com [prefix] opcional. */
        fun fromDirectory(dir: File, prefix: String = ""): List<PkgVirtualEntry> {
            require(dir.isDirectory) { "Pasta não encontrada: ${dir.name}" }
            val base = prefix.trim('/')
            val out = ArrayList<PkgVirtualEntry>()
            if (base.isNotEmpty()) out += Directory(base)
            fun walk(d: File, rel: String) {
                val children = d.listFiles()?.sortedBy { it.name } ?: return
                for (c in children) {
                    val path = if (rel.isEmpty()) c.name else "$rel/${c.name}"
                    if (c.isDirectory) {
                        out += Directory(path)
                        walk(c, path)
                    } else if (c.isFile) {
                        out += FromFile(path, c)
                    }
                }
            }
            walk(dir, base)
            return out
        }
    }
}
