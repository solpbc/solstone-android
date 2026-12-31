// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.rust

import java.nio.ByteBuffer

/**
 * The end of a clip a Garmin watch recorded, as a clip of its own. Its start went to another phone.
 * [leftOut] says that whole pages of it aren't in [audio].
 */
class GarminRest private constructor(
    val skippedMs: Long,
    val lengthMs: Long,
    val leftOut: Boolean,
    val audio: ByteArray,
) {
    companion object {
        /**
         * [clip] is what came of it, and may begin in the middle of a page. Null when no sound is left in
         * it. Throws when the shared code gave up, which says nothing about the sound.
         */
        fun of(clip: ByteArray): GarminRest? {
            val answer = ByteBuffer.wrap(PhoneRust.garminRest(clip))
            val found = answer.get().toInt()
            if (found == 0) return null
            val skipped = answer.long / SAMPLES_PER_MS
            val length = answer.long / SAMPLES_PER_MS
            return GarminRest(skipped, length, found == 2, ByteArray(answer.remaining()).also(answer::get))
        }

        private const val SAMPLES_PER_MS = 48
    }
}
