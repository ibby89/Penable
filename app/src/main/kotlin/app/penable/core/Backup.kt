/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** The file needs a password, or the one given is not it. */
class WrongPassword : IOException("password needed or wrong")

/**
 * A backup, and equally a single shared notebook: a library directory zipped. With
 * a password the zip is encrypted in pieces (AES-256-GCM, key from PBKDF2), so a
 * file of any size needs little memory and any change to it is noticed.
 */
object Backup {
    private val PLAIN = byteArrayOf('R'.code.toByte(), 'N'.code.toByte(), 'B'.code.toByte(), '1'.code.toByte())
    private val LOCKED = byteArrayOf('R'.code.toByte(), 'N'.code.toByte(), 'B'.code.toByte(), 'F'.code.toByte())
    /** As up to version 0.0.3, whose keys took fewer rounds. Only read. */
    private val LOCKED_OLD = byteArrayOf('R'.code.toByte(), 'N'.code.toByte(), 'B'.code.toByte(), 'E'.code.toByte())
    private const val PIECE = 1 shl 16
    private const val ROUNDS = 600_000
    private const val ROUNDS_OLD = 210_000
    private val PARTS = Regex("library\\.rnl|(pages/\\d+\\.rnj)|(pdf/\\d+(\\.view)?\\.pdf)|(images/[0-9a-zA-Z_-]+\\.[a-z]+)")

    /** [files] are paths within a library directory and where to read each from. */
    fun write(files: List<Pair<String, File>>, out: OutputStream, password: String? = null) {
        val to = BufferedOutputStream(out, PIECE)
        val sink: OutputStream = if (password.isNullOrEmpty()) {
            to.write(PLAIN)
            to
        } else {
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            to.write(LOCKED)
            to.write(salt)
            Sealed(DataOutputStream(to), key(password, salt, ROUNDS))
        }
        ZipOutputStream(sink).use { zip ->
            for ((name, file) in files) {
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    /** Every file of the library directory [dir] that a backup carries. */
    fun filesOf(dir: File): List<Pair<String, File>> =
        (listOf("library.rnl") + listOf("pages", "pdf", "images").flatMap { folder ->
            File(dir, folder).list().orEmpty().sorted().map { "$folder/$it" }
        }).filter { PARTS.matches(it) && File(dir, it).isFile }.map { it to File(dir, it) }

    fun needsPassword(from: InputStream): Boolean {
        val head = ByteArray(4)
        DataInputStream(from).readFully(head)
        return head.contentEquals(LOCKED) || head.contentEquals(LOCKED_OLD)
    }

    /** Unpacks into the empty directory [into]. Throws if the file is not whole and ours. */
    fun read(from: InputStream, into: File, password: String? = null, reserve: Long = 256L shl 20) {
        // A hostile file must not fill the tablet: stop with this much space still free.
        var room = into.usableSpace - reserve
        val input = DataInputStream(BufferedInputStream(from, PIECE))
        val head = ByteArray(4)
        input.readFully(head)
        val body: InputStream = when {
            head.contentEquals(PLAIN) -> input
            head.contentEquals(LOCKED) || head.contentEquals(LOCKED_OLD) -> {
                if (password.isNullOrEmpty()) throw WrongPassword()
                val salt = ByteArray(16).also { input.readFully(it) }
                Opened(input, key(password, salt, if (head.contentEquals(LOCKED)) ROUNDS else ROUNDS_OLD))
            }
            else -> throw IOException("not a Penable file")
        }
        var index = false
        ZipInputStream(body).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                // Only names a library has, so nothing can be written anywhere else.
                if (!PARTS.matches(entry.name)) throw IOException("unexpected ${entry.name}")
                val file = File(into, entry.name)
                file.parentFile!!.mkdirs()
                file.outputStream().use { out ->
                    val chunk = ByteArray(PIECE)
                    while (true) {
                        val n = zip.read(chunk)
                        if (n < 0) break
                        room -= n
                        if (room < 0) throw IOException("not enough space")
                        out.write(chunk, 0, n)
                    }
                }
                if (entry.name == "library.rnl") index = true
            }
            // Read to the very end, so that a file cut short is not accepted.
            while (body.read(ByteArray(4096)) >= 0) Unit
        }
        if (!index) throw IOException("no library in the file")
    }

    private fun key(password: String, salt: ByteArray, rounds: Int): SecretKey {
        val spec = PBEKeySpec(password.toCharArray(), salt, rounds, 256)
        return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
    }

    private fun cipher(mode: Int, key: SecretKey, number: Long, last: Boolean): Cipher {
        val nonce = ByteArray(12)
        for (i in 0 until 8) nonce[11 - i] = (number ushr (8 * i)).toByte()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD(byteArrayOf(if (last) 1 else 0))
        }
    }

    /** Pieces of [PIECE] bytes, each sealed; the last is marked so truncation shows. */
    private class Sealed(private val out: DataOutputStream, private val key: SecretKey) : OutputStream() {
        private val buffer = ByteArray(PIECE)
        private var used = 0
        private var number = 0L
        private var closed = false

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            while (at < off + len) {
                if (used == PIECE) piece(false)
                val n = minOf(PIECE - used, off + len - at)
                b.copyInto(buffer, used, at, at + n)
                used += n
                at += n
            }
        }

        private fun piece(last: Boolean) {
            val sealed = cipher(Cipher.ENCRYPT_MODE, key, number++, last).doFinal(buffer, 0, used)
            out.writeBoolean(last)
            out.writeInt(sealed.size)
            out.write(sealed)
            used = 0
        }

        override fun close() {
            if (closed) return
            closed = true
            piece(true)
            out.close()
        }
    }

    private class Opened(private val input: DataInputStream, private val key: SecretKey) : FilterInputStream(input) {
        private var plain = ByteArray(0)
        private var at = 0
        private var number = 0L
        private var finished = false

        private fun fill(): Boolean {
            while (at == plain.size) {
                if (finished) return false
                val last = input.readBoolean()
                val size = input.readInt()
                if (size < 16 || size > PIECE + 16) throw IOException("damaged")
                val sealed = ByteArray(size).also { input.readFully(it) }
                plain = try {
                    cipher(Cipher.DECRYPT_MODE, key, number, last).doFinal(sealed)
                } catch (e: GeneralSecurityException) {
                    // The first piece failing means the password; later ones, the file.
                    if (number == 0L) throw WrongPassword() else throw IOException("damaged", e)
                }
                number++
                at = 0
                finished = last
            }
            return true
        }

        override fun read(): Int = if (fill()) plain[at++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, plain.size - at)
            plain.copyInto(b, off, at, at + n)
            at += n
            return n
        }

        override fun available() = plain.size - at
    }
}

/** Both names: automatic backups made before the rename still count and age out. */
private val AUTO_NAMES = listOf("Penable auto ", "ReaNotes auto ")

/** The automatic backups beyond the newest [keep], by the date in the name. Other files are never listed. */
fun staleBackups(names: List<String>, keep: Int): List<String> =
    names.filter { name -> AUTO_NAMES.any(name::startsWith) }
        .sortedByDescending { it.substringAfter(" auto ") }
        .drop(keep)
