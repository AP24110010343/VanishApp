package com.example.vanish.call

/**
 * Pure-Kotlin call quality presets and SDP tuning utilities.
 * Zero WebRTC class dependency so JVM unit tests run fast.
 */
enum class CallQualityProfile(
    val displayName: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val startBitrateKbps: Int,
    val minBitrateKbps: Int,
    val maxBitrateKbps: Int,
    val audioBitrateBps: Int,
    val audioStereo: Boolean
) {
    BALANCED(
        displayName = "Balanced 720p30",
        width = 1280,
        height = 720,
        fps = 30,
        startBitrateKbps = 1500,
        minBitrateKbps = 500,
        maxBitrateKbps = 4000,
        audioBitrateBps = 96000,
        audioStereo = false
    ),
    ULTRA_WIFI(
        displayName = "Wi-Fi Max 1080p60",
        width = 1920,
        height = 1080,
        fps = 60,
        startBitrateKbps = 6000,
        minBitrateKbps = 2000,
        maxBitrateKbps = 25000,
        audioBitrateBps = 160000,
        audioStereo = true
    ),
    EXTREME_4K(
        displayName = "Extreme 4K30",
        width = 3840,
        height = 2160,
        fps = 30,
        startBitrateKbps = 10000,
        minBitrateKbps = 4000,
        maxBitrateKbps = 35000,
        audioBitrateBps = 192000,
        audioStereo = true
    );

    companion object {
        private val OPUS_RTPMAP_REGEX =
            Regex("^a=rtpmap:(\\d+)\\s+opus/48000/2\\b", RegexOption.IGNORE_CASE)
        private val VIDEO_RTPMAP_REGEX =
            Regex("^a=rtpmap:(\\d+)\\s+(H264|VP9|VP8|AV1)/\\d+\\b", RegexOption.IGNORE_CASE)

        /**
         * Tunes Opus audio parameters in [sdp] according to [profile].
         * Updates an existing `a=fmtp:<pt>` line or inserts one right after the Opus `a=rtpmap` line.
         * Preserves original CRLF (`\r\n`) or LF (`\n`) line endings.
         */
        fun tuneOpusInSdp(sdp: String, profile: CallQualityProfile): String {
            if (sdp.isEmpty()) return sdp
            val newline = if (sdp.contains("\r\n")) "\r\n" else "\n"
            val hasTrailingNewline = sdp.endsWith("\n")
            val lines = sdp.split(Regex("\\r?\\n")).toMutableList()
            if (hasTrailingNewline && lines.isNotEmpty() && lines.last().isEmpty()) {
                lines.removeAt(lines.lastIndex)
            }

            val audioSectionStart = lines.indexOfFirst { it.startsWith("m=audio ") }
            if (audioSectionStart == -1) return sdp
            val nextSectionOffset = lines.drop(audioSectionStart + 1).indexOfFirst { it.startsWith("m=") }
            val audioSectionEnd = if (nextSectionOffset == -1) lines.size else audioSectionStart + 1 + nextSectionOffset

            val rtpmapIndex = (audioSectionStart until audioSectionEnd).firstOrNull {
                OPUS_RTPMAP_REGEX.containsMatchIn(lines[it])
            } ?: return sdp

            val opusPt = OPUS_RTPMAP_REGEX.find(lines[rtpmapIndex])?.groupValues?.get(1) ?: return sdp
            val stereoFlag = if (profile.audioStereo) "1" else "0"
            val desiredParams = linkedMapOf(
                "minptime" to "10",
                "useinbandfec" to "1",
                "usedtx" to "0",
                "maxaveragebitrate" to profile.audioBitrateBps.toString(),
                "stereo" to stereoFlag,
                "sprop-stereo" to stereoFlag
            )

            val fmtpPrefix = "a=fmtp:$opusPt "
            val fmtpIndex = (audioSectionStart until audioSectionEnd).firstOrNull {
                lines[it].startsWith(fmtpPrefix)
            } ?: -1
            if (fmtpIndex != -1) {
                lines[fmtpIndex] = mergeFmtpLine(opusPt, lines[fmtpIndex].removePrefix(fmtpPrefix), desiredParams)
            } else {
                val paramStr = desiredParams.entries.joinToString(";") { "${it.key}=${it.value}" }
                lines.add(rtpmapIndex + 1, "a=fmtp:$opusPt $paramStr")
            }

            return joinWithNewline(lines, newline, hasTrailingNewline)
        }

        /**
         * Tunes video bitrate constraints in [sdp] under the `m=video` media section.
         * Sets/replaces `b=AS:<maxBitrateKbps>` and `b=TIAS:<maxBitrateKbps * 1000>` and merges
         * `x-google-*-bitrate` hints into `a=fmtp:<pt>` for H264/VP9/VP8/AV1 without clobbering
         * existing codec parameters. No-op when there is no `m=video` section.
         */
        fun tuneVideoBitrateInSdp(sdp: String, profile: CallQualityProfile): String {
            if (sdp.isEmpty()) return sdp
            val newline = if (sdp.contains("\r\n")) "\r\n" else "\n"
            val hasTrailingNewline = sdp.endsWith("\n")
            val lines = sdp.split(Regex("\\r?\\n")).toMutableList()
            if (hasTrailingNewline && lines.isNotEmpty() && lines.last().isEmpty()) {
                lines.removeAt(lines.lastIndex)
            }

            val videoStart = lines.indexOfFirst { it.startsWith("m=video ") }
            if (videoStart == -1) return sdp

            var videoEnd = lines.size
            for (i in (videoStart + 1) until lines.size) {
                if (lines[i].startsWith("m=")) {
                    videoEnd = i
                    break
                }
            }

            val videoSection = lines.subList(videoStart, videoEnd).toMutableList()

            // Remove any existing AS / TIAS bandwidth lines in the video section
            videoSection.removeAll { it.startsWith("b=AS:") || it.startsWith("b=TIAS:") }

            // Insert b=AS and b=TIAS right after c=IN ... if present, else right after m=video ...
            val cLineIdx = videoSection.indexOfFirst { it.startsWith("c=IN ") }
            val insertBwIdx = if (cLineIdx != -1) cLineIdx + 1 else 1
            val asLine = "b=AS:${profile.maxBitrateKbps}"
            val tiasLine = "b=TIAS:${profile.maxBitrateKbps.toLong() * 1000L}"
            videoSection.add(insertBwIdx, asLine)
            videoSection.add(insertBwIdx + 1, tiasLine)

            // Collect video codec payload types -> their rtpmap line indices
            val bitrateParams = linkedMapOf(
                "x-google-min-bitrate" to profile.minBitrateKbps.toString(),
                "x-google-start-bitrate" to profile.startBitrateKbps.toString(),
                "x-google-max-bitrate" to profile.maxBitrateKbps.toString()
            )

            val codecPts = mutableListOf<String>()
            for (line in videoSection) {
                val match = VIDEO_RTPMAP_REGEX.find(line) ?: continue
                val pt = match.groupValues[1]
                if (pt !in codecPts) codecPts.add(pt)
            }

            for (pt in codecPts) {
                val fmtpPrefix = "a=fmtp:$pt "
                val fmtpIdx = videoSection.indexOfFirst { it.startsWith(fmtpPrefix) }
                if (fmtpIdx != -1) {
                    val existing = videoSection[fmtpIdx].removePrefix(fmtpPrefix)
                    videoSection[fmtpIdx] = mergeFmtpLine(pt, existing, bitrateParams)
                } else {
                    val rtpmapIdx = videoSection.indexOfFirst {
                        val match = VIDEO_RTPMAP_REGEX.find(it)
                        match != null && match.groupValues[1] == pt
                    }
                    if (rtpmapIdx != -1) {
                        val paramStr = bitrateParams.entries.joinToString(";") { "${it.key}=${it.value}" }
                        videoSection.add(rtpmapIdx + 1, "a=fmtp:$pt $paramStr")
                    }
                }
            }

            val updated = mutableListOf<String>()
            updated.addAll(lines.subList(0, videoStart))
            updated.addAll(videoSection)
            updated.addAll(lines.subList(videoEnd, lines.size))

            return joinWithNewline(updated, newline, hasTrailingNewline)
        }

        /**
         * Applies Opus tuning and (when [isVideo] is true) video bitrate tuning to [sdp].
         */
        fun tuneSdp(sdp: String, profile: CallQualityProfile, isVideo: Boolean): String {
            val opusTuned = tuneOpusInSdp(sdp, profile)
            return if (isVideo) tuneVideoBitrateInSdp(opusTuned, profile) else opusTuned
        }

        private fun mergeFmtpLine(
            payloadType: String,
            existingParamsRaw: String,
            updates: Map<String, String>
        ): String {
            val merged = LinkedHashMap<String, String>()
            val unkeyed = mutableListOf<String>()

            existingParamsRaw.split(";").forEach { raw ->
                val token = raw.trim()
                if (token.isEmpty()) return@forEach
                val eq = token.indexOf('=')
                if (eq > 0) {
                    val key = token.substring(0, eq).trim()
                    val value = token.substring(eq + 1).trim()
                    merged[key] = value
                } else {
                    unkeyed.add(token)
                }
            }

            for ((k, v) in updates) {
                merged[k] = v
            }

            val parts = mutableListOf<String>()
            parts.addAll(unkeyed)
            merged.entries.forEach { (k, v) -> parts.add("$k=$v") }
            return "a=fmtp:$payloadType ${parts.joinToString(";")}"
        }

        private fun joinWithNewline(
            lines: List<String>,
            newline: String,
            hasTrailingNewline: Boolean
        ): String {
            val joined = lines.joinToString(newline)
            return if (hasTrailingNewline) joined + newline else joined
        }
    }
}
