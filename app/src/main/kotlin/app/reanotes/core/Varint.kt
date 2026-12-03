/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** Seven bits per byte, low first. */
internal fun DataOutputStream.writeVar(value: Long) {
    var v = value
    while (v and 0x7F.inv().toLong() != 0L) {
        writeByte((v.toInt() and 0x7F) or 0x80)
        v = v ushr 7
    }
    writeByte(v.toInt())
}

internal fun DataInputStream.readVar(): Long {
    var value = 0L
    for (shift in 0 until 64 step 7) {
        val b = readByte().toInt()
        value = value or ((b and 0x7F).toLong() shl shift)
        if (b >= 0) return value
    }
    throw IOException("bad number")
}

/** Small numbers of either sign stay short. */
internal fun DataOutputStream.writeSigned(value: Long) = writeVar((value shl 1) xor (value shr 63))

internal fun DataInputStream.readSigned(): Long = readVar().let { (it ushr 1) xor -(it and 1) }
