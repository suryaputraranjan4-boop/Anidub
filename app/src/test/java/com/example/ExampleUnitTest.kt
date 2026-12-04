package com.example

import com.example.data.local.DictionaryEntryEntity
import com.example.engine.AudioDspEngine
import com.example.engine.FinalVerificationAgent
import com.example.engine.HinglishTtsNormalizer
import com.example.engine.PcmAudioBuffer
import com.example.engine.WeSpeakerEmbeddingOnnxEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class ExampleUnitTest {

    @Test
    fun verifyGlobalDialogueNumberingAndCharacterWiseBatchOrder() {
        data class RawDialogue(val order: Int, val speaker: String)
        val originalChronological = listOf(
            RawDialogue(1, "A"),
            RawDialogue(2, "B"),
            RawDialogue(3, "C"),
            RawDialogue(4, "A"),
            RawDialogue(5, "B"),
            RawDialogue(6, "A"),
            RawDialogue(7, "C")
        )

        val numberedIds = originalChronological.map { "${it.speaker}-%03d".format(it.order) }
        assertEquals(
            listOf("A-001", "B-002", "C-003", "A-004", "B-005", "A-006", "C-007"),
            numberedIds
        )

        // Group into character-wise generation batches A -> B -> C sorted by global order
        val batches = originalChronological
            .groupBy { it.speaker }
            .toSortedMap()
            .mapValues { (_, list) ->
                list.sortedBy { it.order }.map { "${it.speaker}-%03d".format(it.order) }
            }

        assertEquals(listOf("A-001", "A-004", "A-006"), batches["A"])
        assertEquals(listOf("B-002", "B-005"), batches["B"])
        assertEquals(listOf("C-003", "C-007"), batches["C"])

        // Reconstruct original chronological timeline order
        val reconstructed = batches.values.flatten().sortedBy { it.substringAfter("-").toInt() }
        assertEquals(
            listOf("A-001", "B-002", "C-003", "A-004", "B-005", "A-006", "C-007"),
            reconstructed
        )
    }

    @Test
    fun verifyMixedScriptPronunciationNormalizerKeepsDisplayTextSeparateAndAppliesPronunciationOverride() {
        val dict = listOf(
            DictionaryEntryEntity(
                dictionaryLevel = "GLOBAL",
                japaneseSourceTerm = "ダンジョン",
                preferredMixedScript = "Dungeon",
                preferredRomanHinglish = "Dungeon",
                preferredHindiWording = "",
                preferredEnglishWording = "Dungeon",
                preserveOriginalEnglish = true,
                pronunciationGuidance = "dun-jun",
                contextNotes = "Keep in English"
            )
        )
        val visible = "मुझे इस Dungeon के अंदर जाना है, but अभी time नहीं है।"
        val normalized = HinglishTtsNormalizer.normalizeForTtsPronunciation(visible, dict)
        assertTrue("TTS text must never contain bracket tags", !normalized.contains("[EN:"))
        assertTrue("TTS text must apply dictionary pronunciation guidance", normalized.contains("dun-jun"))
        assertTrue("Display text itself must remain untouched Devanagari + English", visible.contains("Dungeon") && visible.contains("मुझे"))
    }

    @Test
    fun verifyAudioOnlyPitchAndSpeakerEmbeddingSimilarity() {
        val sr = 24000
        val samplesA1 = ShortArray(sr) { i ->
            (sin(2.0 * PI * 135.0 * (i.toDouble() / sr)) * 18000).toInt().toShort()
        }
        val samplesA2 = ShortArray(sr) { i ->
            (sin(2.0 * PI * 136.0 * (i.toDouble() / sr)) * 17500).toInt().toShort()
        }
        val feat1 = AudioDspEngine.analyzeVoiceSegment(PcmAudioBuffer(samplesA1, sr, 1))
        val feat2 = AudioDspEngine.analyzeVoiceSegment(PcmAudioBuffer(samplesA2, sr, 1))
        val sim = AudioDspEngine.computeCosineSimilarity(feat1.embedding, feat2.embedding)
        assertTrue("Expected high similarity for same speaker voice frequency, got $sim", sim > 0.90f)
    }

    @Test
    fun verifySpectralCentroidUsesTheActualSpectrum() {
        val sampleRate = 24000
        val lowTone = ShortArray(sampleRate) { i ->
            (sin(2.0 * PI * 120.0 * i / sampleRate) * 18000).toInt().toShort()
        }
        val highTone = ShortArray(sampleRate) { i ->
            (sin(2.0 * PI * 2000.0 * i / sampleRate) * 18000).toInt().toShort()
        }

        val lowCentroid = AudioDspEngine.computeSpectralCentroidHz(lowTone, sampleRate)
        val highCentroid = AudioDspEngine.computeSpectralCentroidHz(highTone, sampleRate)

        assertTrue("Centroid should be positive for a real tone", lowCentroid > 0f)
        assertTrue(
            "A 2 kHz tone should have a higher centroid than a 120 Hz tone: low=$lowCentroid high=$highCentroid",
            highCentroid > lowCentroid * 5f
        )
    }

    @Test
    fun verifyExtractorFlagsAreMappedToCodecFlags() {
        assertEquals(
            android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME,
            AudioDspEngine.mapExtractorSampleFlagsToCodecBufferFlags(android.media.MediaExtractor.SAMPLE_FLAG_SYNC)
        )
        assertEquals(0, AudioDspEngine.mapExtractorSampleFlagsToCodecBufferFlags(0))
        try {
            AudioDspEngine.mapExtractorSampleFlagsToCodecBufferFlags(android.media.MediaExtractor.SAMPLE_FLAG_ENCRYPTED)
            throw AssertionError("Encrypted source samples must be rejected for ordinary MP4 remuxing.")
        } catch (_: IllegalArgumentException) {
            // Expected: encrypted packets cannot be muxed as unencrypted video samples.
        }
    }

    @Test
    fun verifyResidualStemsExactlyReconstructPcmMaster() {
        val sourceSamples = listOf(-32768, -30000, -1000, 0, 1000, 30000, 32767)
        val candidateSamples = listOf(-32768, -12000, -1, 0, 1, 12000, 32767)
        for (source in sourceSamples) {
            for (candidate in candidateSamples) {
                val (vocal, background) = AudioDspEngine.complementarySamplePair(source, candidate)
                assertEquals(source, vocal.toInt() + background.toInt())
            }
        }
    }

    @Test
    fun verifyWeSpeakerFrontendProducesFinite80BinFbank() {
        val sampleRate = 16000
        val input = ShortArray(sampleRate * 2) { index ->
            val fundamental = sin(2.0 * PI * 180.0 * index / sampleRate)
            val harmonic = 0.35 * sin(2.0 * PI * 360.0 * index / sampleRate)
            ((fundamental + harmonic) * 9000.0).toInt().toShort()
        }

        val features = WeSpeakerEmbeddingOnnxEngine.computeLogMelFbank(input, sampleRate)

        assertTrue("Two seconds of audio should produce multiple fbank frames", features.size > 100)
        assertTrue("Each fbank frame must contain 80 mel bins", features.all { it.size == 80 })
        assertTrue("Fbank features must be finite", features.all { frame -> frame.all { it.isFinite() } })
    }

    @Test
    fun verifyWeSpeakerRejectsFeatureWindowsShorterThanTheModelMinimum() {
        assertEquals(false, WeSpeakerEmbeddingOnnxEngine.hasMinimumInferenceFrames(198))
        assertEquals(false, WeSpeakerEmbeddingOnnxEngine.hasMinimumInferenceFrames(199))
        assertEquals(true, WeSpeakerEmbeddingOnnxEngine.hasMinimumInferenceFrames(200))
        assertEquals(true, WeSpeakerEmbeddingOnnxEngine.hasMinimumInferenceFrames(300))
        assertEquals(false, WeSpeakerEmbeddingOnnxEngine.hasMinimumAudioDuration(2_019L))
        assertEquals(true, WeSpeakerEmbeddingOnnxEngine.hasMinimumAudioDuration(2_020L))
    }

    @Test
    fun verifyWeSpeakerFrontendRejectsNon16kAudioWithoutResampling() {
        val input = ShortArray(8000) { 1000 }
        try {
            WeSpeakerEmbeddingOnnxEngine.computeLogMelFbank(input, 8000)
            throw AssertionError("The fbank frontend must reject non-16 kHz input.")
        } catch (_: IllegalArgumentException) {
            // Expected: the caller must resample before feature extraction.
        }
    }

    @Test
    fun verifySpeakerEmbeddingCentroidUpdatesWithEveryMatchedDialogue() {
        val first = floatArrayOf(1f, 0f, 0f)
        val second = floatArrayOf(0f, 1f, 0f)
        val third = floatArrayOf(0f, 0f, 1f)

        val afterSecond = AudioDspEngine.mergeNormalizedEmbeddingCentroid(first, second, 1)
        val afterThird = AudioDspEngine.mergeNormalizedEmbeddingCentroid(afterSecond, third, 2)

        assertTrue(afterSecond[0] > 0f && afterSecond[1] > 0f)
        assertEquals(
            1f,
            kotlin.math.sqrt(afterThird.sumOf { it.toDouble() * it.toDouble() }).toFloat(),
            0.0001f
        )
        assertTrue(afterThird[0] > 0f && afterThird[1] > 0f && afterThird[2] > 0f)
    }

    @Test
    fun verifyAndroidOnlyModelCatalogHonestyAndExactSizes() {
        val catalog = com.example.engine.VerifiedModelCatalog.buildVerifiedModelCatalog()
        assertEquals(
            "Expected 11 catalog entries (3 downloadable neural + 1 Direct Gemini + 3 built-in local + 4 unsupported desktop PyTorch)",
            11,
            catalog.size
        )

        for (model in catalog) {
            val files = com.example.engine.VerifiedModelCatalog.parseManifest(model.filesManifestJson)
            assertTrue(
                "Model ${model.modelId} must never download README.md",
                !model.downloadArtifactUrl.endsWith("README.md", ignoreCase = true)
            )
            for (file in files) {
                assertTrue(
                    "Artifact ${file.relativePath} in ${model.modelId} must never point to README.md",
                    !file.downloadUrl.endsWith("README.md", ignoreCase = true)
                )
            }

            val reserialized = com.example.engine.VerifiedModelCatalog.serializeManifest(files)
            val reparsed = com.example.engine.VerifiedModelCatalog.parseManifest(reserialized)
            assertEquals("Manifest round-trip mismatch for ${model.modelId}", files, reparsed)
        }

        // Only the two VoxCPM2 GGUF files, Silero VAD, and WeSpeaker are downloadable on Android.
        val downloadable = catalog.filter { com.example.engine.VerifiedModelCatalog.isDownloadablePackage(it) }
        assertEquals(
            listOf("voxcpm2_gguf", "silero_vad_onnx", "wespeaker_voxceleb_resnet34"),
            downloadable.map { it.modelId }
        )

        val voxcpm2 = catalog.first { it.modelId == "voxcpm2_gguf" }
        assertEquals(2_827_471_232L, voxcpm2.expectedSizeBytes)
        assertEquals(2, voxcpm2.totalFilesCount)
        assertEquals(com.example.engine.VerifiedModelCatalog.RUNTIME_LLAMA_CPP_OMNI_GGUF, voxcpm2.runtimeCompatibility)
        val voxFiles = com.example.engine.VerifiedModelCatalog.parseManifest(voxcpm2.filesManifestJson)
        assertEquals(2, voxFiles.size)
        assertEquals("VoxCPM2-BaseLM-Q4_K_M.gguf", voxFiles[0].filename)
        assertEquals(1_002_374_880L, voxFiles[0].expectedBytes)
        assertEquals(
            "75806a47e11d48499a9ebcb9c0ca0750117975d08364043ecf7229625aaa160d",
            voxFiles[0].expectedSha256
        )
        assertEquals("VoxCPM2-Acoustic-F16.gguf", voxFiles[1].filename)
        assertEquals(1_825_096_352L, voxFiles[1].expectedBytes)
        assertEquals(
            "5bde898488ad635ff55d24da53543768fa33d5e5cdc538ce190e5ef831038e85",
            voxFiles[1].expectedSha256
        )

        val silero = catalog.first { it.modelId == "silero_vad_onnx" }
        assertEquals(2_244_097L, silero.expectedSizeBytes)
        assertEquals(2, silero.totalFilesCount)
        assertEquals(com.example.engine.VerifiedModelCatalog.RUNTIME_ONNX_COMPATIBLE, silero.runtimeCompatibility)

        // WeSpeaker has a pinned SHA-256 but intentionally no invented remote byte count.
        val weSpeaker = catalog.first { it.modelId == "wespeaker_voxceleb_resnet34" }
        assertEquals(0L, weSpeaker.expectedSizeBytes)
        assertEquals(false, weSpeaker.isSizeKnown)
        assertEquals(1, weSpeaker.totalFilesCount)
        assertEquals(com.example.engine.VerifiedModelCatalog.RUNTIME_ONNX_COMPATIBLE, weSpeaker.runtimeCompatibility)
        val weSpeakerFiles = com.example.engine.VerifiedModelCatalog.parseManifest(weSpeaker.filesManifestJson)
        assertEquals(1, weSpeakerFiles.size)
        assertEquals("wespeaker_voxceleb_resnet34.onnx", weSpeakerFiles.single().filename)
        assertEquals(
            "9fea6516d7ad6bf0a76c7689f5a49b65d330fad6dde96c91bb4435ffbfe056a1",
            weSpeakerFiles.single().expectedSha256
        )

        // Direct Gemini API is the sole online AI service
        val gemini = catalog.first { it.modelId == "direct_gemini_api" }
        assertEquals(com.example.engine.VerifiedModelCatalog.RUNTIME_DIRECT_GEMINI_API, gemini.runtimeCompatibility)

        // Whisper Large V3 Turbo and WhisperX Alignment Pipeline must be clearly distinguished & honest
        val whisper = catalog.first { it.modelId == "whisper_large_v3_turbo" }
        assertEquals(1_622_443_339L, whisper.expectedSizeBytes)
        assertEquals(com.example.engine.VerifiedModelCatalog.RUNTIME_UNSUPPORTED_ON_ANDROID, whisper.runtimeCompatibility)
        assertEquals("UNSUPPORTED_ON_ANDROID", whisper.downloadState)

        val whisperX = catalog.first { it.modelId == "whisperx_alignment_pipeline" }
        assertEquals(com.example.engine.VerifiedModelCatalog.RUNTIME_UNSUPPORTED_ON_ANDROID, whisperX.runtimeCompatibility)
        assertEquals("UNSUPPORTED_ON_ANDROID", whisperX.downloadState)

        // All legacy TTS catalog entries MUST be completely absent
        assertTrue(catalog.none { it.modelId == "android_system_tts_fallback" })
        assertTrue(catalog.none { it.modelId == "chatterbox_multilingual_v3" })
        assertTrue(catalog.none { it.modelId == "f5_tts_hindi_24khz" })

        // Duplicate WeSpeaker entry must not exist
        assertTrue(catalog.none { it.modelId == "wespeaker_voxceleb_resnet34_lm" })
    }

    @Test
    fun verifyDialogueSyncToleranceRejectsFalseSuccessfulTiming() {
        assertTrue(
            FinalVerificationAgent.isDialogueDurationWithinTolerance(
                actualDurationMs = 1400L,
                targetDurationMs = 1000L
            )
        )
        assertTrue(
            FinalVerificationAgent.isDialogueDurationWithinTolerance(
                actualDurationMs = 600L,
                targetDurationMs = 1000L
            )
        )
        assertTrue(
            FinalVerificationAgent.isDialogueDurationWithinTolerance(
                actualDurationMs = 220L,
                targetDurationMs = 100L
            )
        )
        assertEquals(
            false,
            FinalVerificationAgent.isDialogueDurationWithinTolerance(
                actualDurationMs = 1401L,
                targetDurationMs = 1000L
            )
        )
    }

    @Test
    fun verifySubtitleGeneratorAndValidatorEndToEnd() {
        val tempDir = java.nio.file.Files.createTempDirectory("sub_test").toFile()
        try {
            val dialogues = listOf(
                com.example.data.local.DialogueSegmentEntity(
                    id = 1L,
                    episodeId = 1L,
                    globalOrderNumber = 1,
                    dialogueId = "A-001",
                    speakerLabel = "A",
                    originalStartMs = 1000L,
                    originalEndMs = 3200L,
                    originalDurationMs = 2200L,
                    transcriptSegmentId = 1L,
                    japaneseText = "絶対に負けない！",
                    romanHinglishText = "मैं बिल्कुल नहीं हारूँगा!",
                    ttsNormalizedText = "मैं बिल्कुल नहीं हारूँगा!",
                    timelineStartMs = 1000L,
                    actualGeneratedDurationMs = 2150L
                ),
                com.example.data.local.DialogueSegmentEntity(
                    id = 2L,
                    episodeId = 1L,
                    globalOrderNumber = 2,
                    dialogueId = "B-002",
                    speakerLabel = "B",
                    originalStartMs = 3600L,
                    originalEndMs = 5600L,
                    originalDurationMs = 2000L,
                    transcriptSegmentId = 2L,
                    japaneseText = "面白いな。",
                    romanHinglishText = "यह काफी interesting है।",
                    ttsNormalizedText = "यह काफी interesting है।",
                    timelineStartMs = 3600L,
                    actualGeneratedDurationMs = 1900L
                )
            )
            val bundle = com.example.engine.SubtitleGenerator.generateAllSubtitles(
                episodeTitle = "Episode 1",
                dialogues = dialogues,
                speakersByLabel = emptyMap(),
                outputDir = tempDir,
                baseFileName = "ep01_test"
            )
            assertTrue("Expected all 4 subtitle files to pass validation: ${bundle.validationIssues}", bundle.validationPassed)
            assertEquals(2, bundle.cueCount)
            assertTrue(bundle.japaneseSrtFile.readText(Charsets.UTF_8).contains("絶対に負けない！"))
            assertTrue(bundle.hindiHinglishSrtFile.readText(Charsets.UTF_8).contains("मैं बिल्कुल नहीं हारूँगा!"))
            assertTrue(bundle.bilingualSrtFile.readText(Charsets.UTF_8).contains("यह काफी interesting है।"))
            assertTrue(bundle.styledAssFile.readText(Charsets.UTF_8).contains("Style: Speaker_A"))

            // Romanized Hindi in mixed-script SRT must fail strict mixed-script validation
            val badRomanSrt = java.io.File(tempDir, "roman_leak.srt")
            badRomanSrt.writeText("1\n00:00:01,000 --> 00:00:03,000\nMujhe tumhare saath jaana hai, lekin time nahi hai.\n", Charsets.UTF_8)
            val badRomanRes = com.example.engine.SubtitleGenerator.validateSubtitleFile(badRomanSrt, enforceMixedScript = true)
            assertEquals("Romanized Hindi SRT must fail mixed-script validation", false, badRomanRes.isValid)

            // Corrupt SRT file must fail validation honestly
            val badSrt = java.io.File(tempDir, "broken.srt")
            badSrt.writeText("1\n00:00:05,000 --> 00:00:02,000\nInvalid reversed timestamps\n", Charsets.UTF_8)
            val badRes = com.example.engine.SubtitleGenerator.validateSubtitleFile(badSrt)
            assertEquals("Reversed timestamp SRT must fail validation", false, badRes.isValid)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyFinalVerificationAgentDetectsValidVsSilentAndMissingAudio() {
        val tempDir = java.nio.file.Files.createTempDirectory("verify_test").toFile()
        try {
            val sr = 24000
            // 1. Write a real non-silent 1-second WAV
            val activeSamples = ShortArray(sr) { i ->
                (sin(2.0 * PI * 220.0 * (i.toDouble() / sr)) * 12000).toInt().toShort()
            }
            val dlgWav = java.io.File(tempDir, "dlg_a_001.wav")
            AudioDspEngine.writeWavFile(dlgWav, PcmAudioBuffer(activeSamples, sr, 1))

            val masterWav = java.io.File(tempDir, "export_master.wav")
            AudioDspEngine.writeWavFile(masterWav, PcmAudioBuffer(activeSamples, sr, 1))

            val dlg = com.example.data.local.DialogueSegmentEntity(
                id = 1L,
                episodeId = 1L,
                globalOrderNumber = 1,
                dialogueId = "A-001",
                speakerLabel = "A",
                originalStartMs = 0L,
                originalEndMs = 1000L,
                originalDurationMs = 1000L,
                transcriptSegmentId = 1L,
                japaneseText = "行くぞ！",
                romanHinglishText = "चलो चलते हैं!",
                ttsNormalizedText = "चलो चलते हैं!",
                generatedAudioPath = dlgWav.absolutePath,
                actualGeneratedDurationMs = 1000L,
                timelineStartMs = 0L
            )
            val subBundle = com.example.engine.SubtitleGenerator.generateAllSubtitles(
                episodeTitle = "Ep 1",
                dialogues = listOf(dlg),
                speakersByLabel = emptyMap(),
                outputDir = tempDir,
                baseFileName = "ep1"
            )

            val okReport = com.example.engine.FinalVerificationAgent.verifyExportedOutput(
                outputFile = masterWav,
                exportFormat = "WAV_AUDIO_ONLY",
                expectedDurationMs = 1000L,
                dialogues = listOf(dlg),
                subtitleFiles = listOf(subBundle.hindiHinglishSrtFile, subBundle.styledAssFile)
            )
            assertTrue("Expected valid export verification to pass: ${okReport.summary}", okReport.passed)

            // 2. Write a completely silent WAV — must FAIL verification honestly!
            val silentWav = java.io.File(tempDir, "silent_master.wav")
            AudioDspEngine.writeWavFile(silentWav, PcmAudioBuffer(ShortArray(sr), sr, 1))
            val silentReport = com.example.engine.FinalVerificationAgent.verifyExportedOutput(
                outputFile = silentWav,
                exportFormat = "WAV_AUDIO_ONLY",
                expectedDurationMs = 1000L,
                dialogues = listOf(dlg),
                subtitleFiles = listOf(subBundle.hindiHinglishSrtFile)
            )
            assertEquals("Silent audio output must fail Final Verification", false, silentReport.passed)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifySpeakableTextPreparationHasNoBracketTagsAndAppliesDictionary() {
        val dict = listOf(
            DictionaryEntryEntity(
                dictionaryLevel = "PROJECT",
                projectId = 1L,
                japaneseSourceTerm = "領域展開",
                preferredMixedScript = "Domain Expansion",
                preferredRomanHinglish = "Domain Expansion",
                preferredHindiWording = "",
                preferredEnglishWording = "Domain Expansion",
                preserveOriginalEnglish = true,
                pronunciationGuidance = "Domain Expansion",
                contextNotes = "Preserve iconic attack name"
            )
        )
        val speakable = HinglishTtsNormalizer.prepareSpeakableText(
            "यह मेरी book है, Domain Expansion!",
            dict,
            projectId = 1L
        )
        assertTrue("Speakable text must not contain [EN: tags", !speakable.contains("[EN:"))
        assertTrue(speakable.contains("book"))
        assertTrue(speakable.contains("Domain Expansion"))
    }

    @Test
    fun verifyStrictWavParserRejectsCorruptFilesAndReadsValidWav() {
        val tempDir = java.nio.file.Files.createTempDirectory("wav_strict_test").toFile()
        try {
            val badFile = java.io.File(tempDir, "not_a_wav.wav")
            badFile.writeText("NOT_RIFF_DATA_AT_ALL_123456789012345678901234567890")
            val badRes = AudioDspEngine.readWavFileStrict(badFile)
            assertEquals("Corrupt non-RIFF file must fail strict WAV parsing", true, badRes.isFailure)

            val sr = 24000
            val sine = ShortArray(sr / 2) { i ->
                (sin(2.0 * PI * 300.0 * (i.toDouble() / sr)) * 10000).toInt().toShort()
            }
            val goodFile = java.io.File(tempDir, "valid.wav")
            AudioDspEngine.writeWavFile(goodFile, PcmAudioBuffer(sine, sr, 1))
            val okRes = AudioDspEngine.readWavFileStrict(goodFile)
            assertTrue("Valid WAV must parse cleanly", okRes.isSuccess)
            assertEquals(sr, okRes.getOrThrow().sampleRateHz)
            assertEquals(sine.size, okRes.getOrThrow().samples.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyWsolaTimeStretchAndSilenceF0Unmeasured() {
        val sr = 24000
        val silent = PcmAudioBuffer(ShortArray(sr / 2), sr, 1)
        val silentFeat = AudioDspEngine.analyzeVoiceSegment(silent)
        assertEquals("Silent segment must report unmeasured F0 = 0f, never invented 185f", 0f, silentFeat.f0MeanHz, 0.001f)

        val tone = ShortArray(sr) { i ->
            (sin(2.0 * PI * 180.0 * (i.toDouble() / sr)) * 14000).toInt().toShort()
        }
        val (stretched, ratio) = AudioDspEngine.timeStretchPcm(PcmAudioBuffer(tone, sr, 1), targetDurationMs = 1250L)
        assertTrue("Stretched duration should be close to 1250ms, got ${stretched.durationMs}", kotlin.math.abs(stretched.durationMs - 1250L) <= 60L)
        assertTrue("Speed factor should reflect expansion (1000/1250 = 0.80x), got $ratio", ratio in 0.75f..0.85f)
        assertTrue("Stretched audio must remain non-silent", AudioDspEngine.computePeakDbfs(stretched) > -20f)
    }

    @Test
    fun verifyAdditiveTwoPassMultitrackMixerProducesNonClippedOutput() {
        val tempDir = java.nio.file.Files.createTempDirectory("mix_test").toFile()
        try {
            val sr = 24000
            val bg = ShortArray(sr * 2) { i ->
                (sin(2.0 * PI * 110.0 * (i.toDouble() / sr)) * 6000).toInt().toShort()
            }
            val clip1 = ShortArray(sr / 2) { i ->
                (sin(2.0 * PI * 440.0 * (i.toDouble() / sr)) * 20000).toInt().toShort()
            }
            val clip2 = ShortArray(sr / 2) { i ->
                (sin(2.0 * PI * 520.0 * (i.toDouble() / sr)) * 20000).toInt().toShort()
            }
            val bgFile = AudioDspEngine.writeWavFile(java.io.File(tempDir, "bg.wav"), PcmAudioBuffer(bg, sr, 1))
            val c1File = AudioDspEngine.writeWavFile(java.io.File(tempDir, "c1.wav"), PcmAudioBuffer(clip1, sr, 1))
            val c2File = AudioDspEngine.writeWavFile(java.io.File(tempDir, "c2.wav"), PcmAudioBuffer(clip2, sr, 1))
            val outFile = java.io.File(tempDir, "mixed.wav")

            val result = AudioDspEngine.mixMultitrackTimeline(
                episodeDurationMs = 2000L,
                sampleRateHz = sr,
                backgroundStemFile = bgFile,
                backgroundGain = 0.8f,
                dialoguePlacements = listOf(
                    com.example.engine.MixPlacementItem("A-001", "A", c1File, startMs = 200L, trackGain = 1.0f),
                    com.example.engine.MixPlacementItem("B-002", "B", c2File, startMs = 300L, trackGain = 1.0f)
                ),
                outputFile = outFile
            )
            assertTrue("Mixed WAV must exist and be non-empty", outFile.exists() && outFile.length() > 44L)
            assertTrue("Mixed peak must be safe (<= 0 dBFS)", result.peakDbfs <= 0.01f)
            assertTrue("Mixed audio must be audible", result.peakDbfs > -20f)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifySubtitleValidatorRejectsPlaceholdersAndOutOfBoundsCues() {
        val tempDir = java.nio.file.Files.createTempDirectory("sub_placeholder_test").toFile()
        try {
            val placeholderSrt = java.io.File(tempDir, "placeholder.srt")
            placeholderSrt.writeText("1\n00:00:01,000 --> 00:00:02,000\n[Unrecognized]\n")
            val res = com.example.engine.SubtitleGenerator.validateSubtitleFile(placeholderSrt, expectedCueCount = 1, episodeDurationMs = 5000L)
            assertEquals("Placeholder text must fail subtitle validation", false, res.isValid)

            val outOfBoundsSrt = java.io.File(tempDir, "oob.srt")
            outOfBoundsSrt.writeText("1\n00:00:10,000 --> 00:00:15,000\nReal spoken line\n")
            val oobRes = com.example.engine.SubtitleGenerator.validateSubtitleFile(outOfBoundsSrt, expectedCueCount = 1, episodeDurationMs = 5000L)
            assertEquals("Out-of-bounds cue must fail subtitle validation", false, oobRes.isValid)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyDirectGeminiApiErrorClassificationAndActiveModelValidation() {
        // Blank/null resolves to current active default (gemini-3.8-flash)
        assertEquals(
            "gemini-3.8-flash",
            com.example.data.remote.DirectGeminiApiClient.normalizeModelName("")
        )
        assertEquals(
            "gemini-3.8-flash",
            com.example.data.remote.DirectGeminiApiClient.normalizeModelName(null)
        )
        // Newer models are NEVER silently rewritten back to outdated models
        assertEquals(
            "gemini-3.8-flash",
            com.example.data.remote.DirectGeminiApiClient.normalizeModelName("gemini-3.8-flash")
        )
        assertEquals(
            "gemini-4-argon",
            com.example.data.remote.DirectGeminiApiClient.normalizeModelName("models/gemini-4-argon")
        )
        assertEquals(
            "gemini-4-carbon",
            com.example.data.remote.DirectGeminiApiClient.normalizeModelName("gemini-4-carbon")
        )

        // Active 2026 models validate cleanly
        for (opt in com.example.data.remote.DirectGeminiApiClient.SUPPORTED_MODELS) {
            val res = com.example.data.remote.DirectGeminiApiClient.validateModelSelection(opt.modelId)
            assertTrue("Expected active model ${opt.modelId} to validate", res.isSuccess)
            assertEquals(opt.modelId, res.getOrThrow())
        }

        // Retired / deprecated / invalid model IDs are explicitly rejected
        val retired25 = com.example.data.remote.DirectGeminiApiClient.validateModelSelection("gemini-2.5-flash")
        assertTrue("Retired gemini-2.5-flash must be rejected", retired25.isFailure)
        val retired20 = com.example.data.remote.DirectGeminiApiClient.validateModelSelection("gemini-2.0-flash")
        assertTrue("Retired gemini-2.0-flash must be rejected", retired20.isFailure)
        val bogusModel = com.example.data.remote.DirectGeminiApiClient.validateModelSelection("gemini-99-fake")
        assertTrue("Unsupported model ID must be rejected", bogusModel.isFailure)

        val invalidKey = com.example.data.remote.DirectGeminiApiClient.classifyHttpError(
            httpCode = 400,
            responseBody = """{"error":{"message":"API_KEY_INVALID: API key not valid."}}"""
        )
        assertEquals(com.example.data.remote.GeminiErrorKind.INVALID_API_KEY, invalidKey.kind)
        assertEquals(
            com.example.data.remote.GeminiConnectionState.AUTH_FAILED,
            com.example.data.remote.DirectGeminiApiClient.mapErrorToConnectionState(invalidKey.kind)
        )

        val unauthorized = com.example.data.remote.DirectGeminiApiClient.classifyHttpError(403, "PERMISSION_DENIED: invalid api key")
        assertEquals(com.example.data.remote.GeminiErrorKind.INVALID_API_KEY, unauthorized.kind)

        val missingModel = com.example.data.remote.DirectGeminiApiClient.classifyHttpError(404, "Model not found")
        assertEquals(com.example.data.remote.GeminiErrorKind.MODEL_NOT_FOUND, missingModel.kind)
        assertEquals(
            com.example.data.remote.GeminiConnectionState.MODEL_UNAVAILABLE,
            com.example.data.remote.DirectGeminiApiClient.mapErrorToConnectionState(missingModel.kind)
        )

        val rateLimited = com.example.data.remote.DirectGeminiApiClient.classifyHttpError(429, "Too many requests, please retry")
        assertEquals(com.example.data.remote.GeminiErrorKind.RATE_LIMITED, rateLimited.kind)
        assertEquals(
            com.example.data.remote.GeminiConnectionState.QUOTA_OR_RATE_LIMITED,
            com.example.data.remote.DirectGeminiApiClient.mapErrorToConnectionState(rateLimited.kind)
        )

        val quotaBilling = com.example.data.remote.DirectGeminiApiClient.classifyHttpError(429, "You exceeded your current quota for billing project")
        assertEquals(com.example.data.remote.GeminiErrorKind.QUOTA_OR_BILLING, quotaBilling.kind)

        val serverErr = com.example.data.remote.DirectGeminiApiClient.classifyHttpError(503, "Service unavailable")
        assertEquals(com.example.data.remote.GeminiErrorKind.SERVER_ERROR, serverErr.kind)
    }

    @Test
    fun verifyMixedScriptLanguageRulesAndThreeTierDictionaryPrecedence() {
        // 1. Mixed-Script validation
        val validMixed = com.example.engine.MixedScriptLanguageEngine.validateMixedScript(
            "मुझे तुम्हारे साथ जाना है, but अभी time नहीं है।"
        )
        assertTrue("Natural Mixed-Script Devanagari + English must pass: ${validMixed.issueSummary}", validMixed.isValid)

        val validEnglish = com.example.engine.MixedScriptLanguageEngine.validateMixedScript(
            "I trusted you, Captain!"
        )
        assertTrue("Intentional pure English dialogue must pass: ${validEnglish.issueSummary}", validEnglish.isValid)

        // Common English words that look like Hindi ('main', 'do', 'log', 'mat', 'bas') must NOT false-positive
        val englishMainDo = com.example.engine.MixedScriptLanguageEngine.validateMixedScript(
            "This is the main plan we need to do before we log out."
        )
        assertTrue("English words 'main'/'do'/'log' must not false-positive: ${englishMainDo.issueSummary}", englishMainDo.isValid)

        val mixedWithMainDo = com.example.engine.MixedScriptLanguageEngine.validateMixedScript(
            "यह हमारा main mission है, do not give up!"
        )
        assertTrue("Mixed-script with English 'main' and 'do' must pass: ${mixedWithMainDo.issueSummary}", mixedWithMainDo.isValid)

        val invalidRoman = com.example.engine.MixedScriptLanguageEngine.validateMixedScript(
            "Mujhe tumhare saath jaana hai, lekin abhi time nahi hai."
        )
        assertEquals("Romanized Hindi sentence must fail mixed-script validation", false, invalidRoman.isValid)

        // 2. 3-tier dictionary isolation & Project > Anime > Global precedence
        val allDicts = listOf(
            DictionaryEntryEntity(
                id = 1L,
                dictionaryLevel = "GLOBAL",
                japaneseSourceTerm = "先輩",
                preferredMixedScript = "सीनियर",
                preferredRomanHinglish = "सीनियर",
                preferredHindiWording = "सीनियर",
                preferredEnglishWording = "Senior",
                pronunciationGuidance = "Senior",
                contextNotes = ""
            ),
            DictionaryEntryEntity(
                id = 2L,
                dictionaryLevel = "ANIME",
                animeSeriesName = "Jujutsu Kaisen",
                japaneseSourceTerm = "先輩",
                preferredMixedScript = "Senpai",
                preferredRomanHinglish = "Senpai",
                preferredHindiWording = "",
                preferredEnglishWording = "Senpai",
                pronunciationGuidance = "Sen-pie",
                contextNotes = ""
            ),
            DictionaryEntryEntity(
                id = 3L,
                dictionaryLevel = "PROJECT",
                projectId = 10L,
                japaneseSourceTerm = "先輩",
                preferredMixedScript = "सेनपाई",
                preferredRomanHinglish = "सेनपाई",
                preferredHindiWording = "सेनपाई",
                preferredEnglishWording = "Senpai",
                pronunciationGuidance = "Sen-pai",
                contextNotes = ""
            ),
            DictionaryEntryEntity(
                id = 4L,
                dictionaryLevel = "PROJECT",
                projectId = 99L, // Different project — must NEVER leak into project 10
                japaneseSourceTerm = "領域展開",
                preferredMixedScript = "WRONG_PROJECT_TERM",
                preferredRomanHinglish = "WRONG_PROJECT_TERM",
                preferredHindiWording = "",
                preferredEnglishWording = "WRONG_PROJECT_TERM",
                pronunciationGuidance = "",
                contextNotes = ""
            )
        )

        val resolvedForProj10 = com.example.engine.MixedScriptLanguageEngine.resolveScopedDictionaries(
            allEntries = allDicts,
            projectId = 10L,
            animeSeriesName = "Jujutsu Kaisen"
        )
        assertEquals("Only Project 10 entry should win for 先輩 and Project 99 must not leak", 1, resolvedForProj10.size)
        assertEquals("सेनपाई", com.example.engine.MixedScriptLanguageEngine.preferredDisplayTerm(resolvedForProj10.first()))

        // 3. Longest-phrase boundary-aware replacement (zero partial-word corruption, zero bracket appending)
        val boundaryDict = listOf(
            DictionaryEntryEntity(
                id = 10L,
                dictionaryLevel = "GLOBAL",
                japaneseSourceTerm = "アート",
                preferredMixedScript = "Art",
                preferredRomanHinglish = "Art",
                preferredHindiWording = "art",
                preferredEnglishWording = "Art",
                pronunciationGuidance = "",
                contextNotes = ""
            )
        )
        val untouched = com.example.engine.MixedScriptLanguageEngine.applyDictionariesToDisplayText(
            displayText = "यह मेरा start point है, art नहीं।",
            japaneseSource = "",
            resolvedEntries = boundaryDict
        )
        assertTrue("Must not corrupt 'start' into 'stArt'", untouched.contains("start"))
        assertTrue("Must replace standalone 'art' with 'Art'", untouched.contains("Art"))
        assertTrue("Must never append parenthetical brackets", !untouched.contains("(Art)"))
    }

    @Test
    fun verifyAcousticPauseSplitterFindsRealSilenceValley() {
        val sr = 24000
        // 3 seconds total: 0..1.2s tone, 1.2..1.8s silence valley, 1.8..3.0s tone
        val samples = ShortArray(sr * 3) { i ->
            val tSec = i.toDouble() / sr
            if (tSec in 1.2..1.8) 0
            else (sin(2.0 * PI * 240.0 * tSec) * 14000).toInt().toShort()
        }
        val pcm = PcmAudioBuffer(samples, sr, 1)
        val splits = AudioDspEngine.splitSegmentByAcousticPauses(
            segmentPcm = pcm,
            segmentStartMs = 10_000L,
            segmentEndMs = 13_000L,
            sentenceWeights = listOf(20, 20)
        )
        assertEquals(2, splits.size)
        assertEquals(10_000L, splits[0].first)
        assertEquals(13_000L, splits[1].second)
        assertEquals("Sub-segments must be contiguous", splits[0].second, splits[1].first)
        assertTrue(
            "Boundary should fall inside the silence valley (11200..11800ms), got ${splits[0].second}",
            splits[0].second in 11_150L..11_850L
        )
    }

    @Test
    fun verifyDictionaryJsonExportImportRoundTripAndTtsCapabilityHonesty() {
        val entries = listOf(
            DictionaryEntryEntity(
                dictionaryLevel = "PROJECT",
                projectId = 7L,
                japaneseSourceTerm = "領域展開",
                preferredMixedScript = "Domain Expansion",
                preferredRomanHinglish = "Domain Expansion",
                preferredHindiWording = "",
                preferredEnglishWording = "Domain Expansion",
                preserveOriginalEnglish = true,
                pronunciationGuidance = "Domain Expansion",
                contextNotes = "Keep attack in English"
            ),
            DictionaryEntryEntity(
                dictionaryLevel = "GLOBAL",
                japaneseSourceTerm = "先輩",
                preferredMixedScript = "सीनियर",
                preferredRomanHinglish = "सीनियर",
                preferredHindiWording = "सीनियर",
                preferredEnglishWording = "Senior",
                preserveOriginalEnglish = false,
                pronunciationGuidance = "Senior",
                contextNotes = "Natural Hindi"
            )
        )
        val json = com.example.engine.MixedScriptLanguageEngine.exportDictionaryEntriesToJson(entries)
        val parsed = com.example.engine.MixedScriptLanguageEngine.parseDictionaryEntriesFromJson(
            json = json,
            fallbackProjectId = 7L,
            fallbackAnimeSeriesName = "Jujutsu Kaisen"
        ).getOrThrow()
        assertEquals(2, parsed.size)
        assertEquals("Domain Expansion", parsed[0].preferredMixedScript)
        assertEquals("PROJECT", parsed[0].dictionaryLevel)
        assertEquals(7L, parsed[0].projectId)
        assertEquals("सीनियर", parsed[1].preferredMixedScript)
        assertEquals("GLOBAL", parsed[1].dictionaryLevel)

        // Verify VoxCPM2 is the SOLE TTS engine with full capabilities
        assertEquals(
            "VoxCPM2 must be the only registered TTS engine",
            1,
            HinglishTtsNormalizer.AVAILABLE_TTS_ENGINES.size
        )
        val vox = HinglishTtsNormalizer.AVAILABLE_TTS_ENGINES.single()
        assertEquals(HinglishTtsNormalizer.VOXCPM2_ENGINE_ID, vox.engineId)
        assertEquals(48000, vox.outputSampleRateHz)
        assertEquals(true, vox.isSupportedOnAndroid)
        assertEquals(true, vox.supportsVoiceCloning)
        assertEquals(true, vox.supportsReferenceAudio)
        assertEquals(true, vox.supportsNeuralEmotionControl)
    }

    @Test
    fun verifyDictionaryImportDeduplicationNormalizationAndIdPreservation() {
        val existing = listOf(
            DictionaryEntryEntity(
                id = 42L,
                dictionaryLevel = "GLOBAL",
                japaneseSourceTerm = "先輩",
                preferredMixedScript = "सीनियर",
                preferredRomanHinglish = "सीनियर",
                preferredHindiWording = "सीनियर",
                preferredEnglishWording = "Senior",
                pronunciationGuidance = "Senior",
                contextNotes = "Original"
            ),
            DictionaryEntryEntity(
                id = 77L,
                dictionaryLevel = "PROJECT",
                projectId = 5L,
                japaneseSourceTerm = "領域展開",
                preferredMixedScript = "Domain Expansion",
                preferredRomanHinglish = "Domain Expansion",
                preferredHindiWording = "",
                preferredEnglishWording = "Domain Expansion",
                pronunciationGuidance = "Domain Expansion",
                contextNotes = "Unchanged"
            )
        )

        val incoming = listOf(
            // 1. Exact duplicate of existing id=77 with trailing punctuation/whitespace -> SKIPPED
            DictionaryEntryEntity(
                dictionaryLevel = "PROJECT",
                projectId = 5L,
                japaneseSourceTerm = "  領域展開！ ",
                preferredMixedScript = "Domain Expansion",
                preferredRomanHinglish = "Domain Expansion",
                preferredHindiWording = "",
                preferredEnglishWording = "Domain Expansion",
                pronunciationGuidance = "Domain Expansion",
                contextNotes = "Unchanged"
            ),
            // 2. Same normalized key as id=42 with updated pronunciation -> UPDATED preserving id=42
            DictionaryEntryEntity(
                dictionaryLevel = "GLOBAL",
                japaneseSourceTerm = "先輩。",
                preferredMixedScript = "सेनपाई",
                preferredRomanHinglish = "सेनपाई",
                preferredHindiWording = "सेनपाई",
                preferredEnglishWording = "Senpai",
                pronunciationGuidance = "Sen-pai",
                contextNotes = "Updated"
            ),
            // 3. Brand new term -> IMPORTED (first occurrence)
            DictionaryEntryEntity(
                dictionaryLevel = "GLOBAL",
                japaneseSourceTerm = "呪術",
                preferredMixedScript = "Jujutsu",
                preferredRomanHinglish = "Jujutsu",
                preferredHindiWording = "",
                preferredEnglishWording = "Jujutsu",
                pronunciationGuidance = "Joo-joot-soo",
                contextNotes = "First copy"
            ),
            // 4. Duplicate of #3 inside the SAME import batch -> deduplicated (no duplicate insert!)
            DictionaryEntryEntity(
                dictionaryLevel = "GLOBAL",
                japaneseSourceTerm = "  呪術  ",
                preferredMixedScript = "Jujutsu",
                preferredRomanHinglish = "Jujutsu",
                preferredHindiWording = "",
                preferredEnglishWording = "Jujutsu",
                pronunciationGuidance = "Joo-joot-soo",
                contextNotes = "First copy"
            ),
            // 5. Invalid entry missing projectId for PROJECT scope -> FAILED
            DictionaryEntryEntity(
                dictionaryLevel = "PROJECT",
                projectId = null,
                japaneseSourceTerm = "魔法",
                preferredMixedScript = "Magic",
                preferredRomanHinglish = "Magic",
                preferredHindiWording = "",
                preferredEnglishWording = "Magic",
                pronunciationGuidance = "",
                contextNotes = ""
            )
        )

        val plan = com.example.engine.MixedScriptLanguageEngine.planDictionaryImport(
            incomingEntries = incoming,
            existingEntries = existing
        )
        assertEquals("Only 1 unique new entry should be inserted", 1, plan.toInsert.size)
        assertEquals("Existing id=42 should be updated in place", 1, plan.toUpdate.size)
        assertEquals("Updated record MUST preserve existing DB id=42", 42L, plan.toUpdate.first().id)
        assertEquals("Expected 2 skipped (1 existing unchanged + 1 in-batch duplicate)", 2, plan.skippedCount)
        assertEquals("Expected 1 failed (missing projectId)", 1, plan.failedCount)
    }

    @Test
    fun verifyStreamingWavInspectionValidationAndStrictFinalVerificationChecks() {
        val tempDir = java.nio.file.Files.createTempDirectory("stream_wav_test").toFile()
        try {
            val sr = 24000
            val tone = ShortArray(sr) { i ->
                (sin(2.0 * PI * 330.0 * (i.toDouble() / sr)) * 12000).toInt().toShort()
            }
            val sourceWav = java.io.File(tempDir, "master_24k.wav")
            AudioDspEngine.writeWavFile(sourceWav, PcmAudioBuffer(tone, sr, 1))

            val strict = AudioDspEngine.validateAudioFileStrict(sourceWav).getOrThrow()
            assertEquals(sr, strict.sampleRateHz)
            assertEquals(1, strict.channels)
            assertTrue("Expected audible non-silent WAV (rms=${strict.rmsDbfs} dBFS)", strict.rmsDbfs > -55.0f)

            // Same-rate WAV export must perform direct lossless copy (wasResampled = false)
            val copyWav = java.io.File(tempDir, "export_24k.wav")
            val copyMeta = AudioDspEngine.exportWavWithMetadata(sourceWav, copyWav, 24000).getOrThrow()
            assertEquals(false, copyMeta.wasResampled)
            assertEquals(24000, copyMeta.sampleRateHz)

            // Different-rate WAV export must honestly report wasResampled = true
            val resampledWav = java.io.File(tempDir, "export_48k.wav")
            val resampledMeta = AudioDspEngine.exportWavWithMetadata(sourceWav, resampledWav, 48000).getOrThrow()
            assertEquals(true, resampledMeta.wasResampled)
            assertEquals(48000, resampledMeta.sampleRateHz)

            // FinalVerificationAgent must FAIL when dialogues list is empty even if background master WAV is audible!
            val emptyDialoguesReport = com.example.engine.FinalVerificationAgent.verifyExportedOutput(
                outputFile = copyWav,
                exportFormat = "WAV_AUDIO_ONLY",
                expectedDurationMs = 1000L,
                dialogues = emptyList(),
                subtitleFiles = emptyList(),
                requireDubbedDialogues = true
            )
            assertEquals(
                "Background-only export with zero dubbed dialogues must FAIL verification",
                false,
                emptyDialoguesReport.passed
            )

            // FinalVerificationAgent must FAIL when a dialogue points to a corrupt WAV even though File.exists() is true
            val corruptDlgWav = java.io.File(tempDir, "corrupt_dlg.wav")
            corruptDlgWav.writeBytes(ByteArray(512) { 0x55 })
            val corruptDlg = com.example.data.local.DialogueSegmentEntity(
                id = 1L,
                episodeId = 1L,
                globalOrderNumber = 1,
                dialogueId = "A-001",
                speakerLabel = "A",
                originalStartMs = 0L,
                originalEndMs = 1000L,
                originalDurationMs = 1000L,
                transcriptSegmentId = 1L,
                japaneseText = "行くぞ！",
                romanHinglishText = "चलो चलते हैं!",
                ttsNormalizedText = "चलो चलते हैं!",
                generatedAudioPath = corruptDlgWav.absolutePath,
                actualGeneratedDurationMs = 1000L,
                timelineStartMs = 0L
            )
            val corruptDlgReport = com.example.engine.FinalVerificationAgent.verifyExportedOutput(
                outputFile = copyWav,
                exportFormat = "WAV_AUDIO_ONLY",
                expectedDurationMs = 1000L,
                dialogues = listOf(corruptDlg),
                subtitleFiles = emptyList(),
                requireDubbedDialogues = true
            )
            assertEquals(
                "Corrupt dialogue WAV must FAIL strict decode check (never pass on File.exists())",
                false,
                corruptDlgReport.passed
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyVoxCpm2EmotionControlPrefixAndPromptSeparation() {
        val visibleDisplay = "मुझे इस Dungeon के अंदर जाना है!"
        val neutralPrefix = HinglishTtsNormalizer.buildVoxCpm2EmotionControlPrefix("NEUTRAL", "")
        assertEquals("NEUTRAL emotion with no style note should not add a control prefix", "", neutralPrefix)

        val angryPrefix = HinglishTtsNormalizer.buildVoxCpm2EmotionControlPrefix("ANGRY", "fierce anime hero")
        assertTrue("Non-neutral emotion prefix must be parenthesized for VoxCPM2", angryPrefix.startsWith("(") && angryPrefix.endsWith(")"))
        assertTrue("Prefix must include speaker style guidance", angryPrefix.contains("fierce anime hero"))

        val (composedText, prefixApplied) = HinglishTtsNormalizer.composeVoxCpm2InputText(
            pronunciationText = visibleDisplay,
            emotion = "WHISPERING",
            speakingStyle = "",
            applyStylePrefix = true
        )
        assertEquals(true, prefixApplied)
        assertTrue("Composed prompt must carry parenthesized style prefix", composedText.startsWith("(") && composedText.contains(visibleDisplay))

        // Continuation mode disables style prefix (applyStylePrefix = false) so it doesn't collide with reference transcript
        val (continuationText, continuationPrefixApplied) = HinglishTtsNormalizer.composeVoxCpm2InputText(
            pronunciationText = visibleDisplay,
            emotion = "ANGRY",
            speakingStyle = "hero",
            applyStylePrefix = false
        )
        assertEquals(false, continuationPrefixApplied)
        assertEquals("Continuation mode must pass raw pronunciation text without style prefix", visibleDisplay, continuationText)
    }

    @Test
    fun verifyVoxCpm2StrictConsentGatedCloningDecision() {
        val tempDir = java.nio.file.Files.createTempDirectory("vox_consent_test").toFile()
        try {
            val sr = 48000
            val tone = ShortArray(sr) { i ->
                (sin(2.0 * PI * 210.0 * (i.toDouble() / sr)) * 12000).toInt().toShort()
            }
            val validRefWav = java.io.File(tempDir, "ref_voice.wav")
            AudioDspEngine.writeWavFile(validRefWav, PcmAudioBuffer(tone, sr, 1))

            // 1. Auto-extracted clip with rightsConsentConfirmed = false MUST block cloning
            val unconsented = com.example.data.local.SpeakerProfileEntity(
                projectId = 1L,
                episodeId = 1L,
                speakerLabel = "A",
                characterName = "Speaker A",
                f0MinHz = 120f,
                f0MaxHz = 260f,
                f0MeanHz = 190f,
                f0StdHz = 22f,
                spectralCentroidHz = 1450f,
                timbreDescriptor = "Balanced",
                speakingSpeedSylPerSec = 4.2f,
                voiceTexture = "Clear",
                speakingStyle = "Natural",
                dominantEmotion = "NEUTRAL",
                speakerEmbeddingJson = "[]",
                voiceReferencePath = validRefWav.absolutePath,
                voiceReferenceId = "ref-a-1",
                rightsConsentConfirmed = false
            )
            val blocked = com.example.engine.VoxCpm2TtsEngine.resolveCloningDecision(unconsented)
            assertEquals(com.example.engine.VoxCpm2CloningMode.NONE, blocked.mode)
            assertEquals(null, blocked.referenceWavPath)

            // 2. Consented speaker with valid WAV and blank transcript -> CONTROLLABLE_CLONE
            val consentedControllable = unconsented.copy(rightsConsentConfirmed = true, referenceTranscript = "")
            val controllable = com.example.engine.VoxCpm2TtsEngine.resolveCloningDecision(consentedControllable)
            assertEquals(com.example.engine.VoxCpm2CloningMode.CONTROLLABLE_CLONE, controllable.mode)
            assertEquals(validRefWav.absolutePath, controllable.referenceWavPath)
            assertEquals(null, controllable.referenceTranscript)

            // 3. Consented speaker with valid WAV and non-blank transcript -> CONTINUATION
            val consentedContinuation = unconsented.copy(
                rightsConsentConfirmed = true,
                referenceTranscript = "यह मेरी reference आवाज़ है।"
            )
            val continuation = com.example.engine.VoxCpm2TtsEngine.resolveCloningDecision(consentedContinuation)
            assertEquals(com.example.engine.VoxCpm2CloningMode.CONTINUATION, continuation.mode)
            assertEquals(validRefWav.absolutePath, continuation.referenceWavPath)
            assertEquals("यह मेरी reference आवाज़ है।", continuation.referenceTranscript)

            // 4. Consented speaker with corrupt/non-WAV reference file -> safely falls back to standalone NONE
            val badRef = java.io.File(tempDir, "corrupt.wav").apply { writeText("INVALID_WAV_BYTES") }
            val badDecision = com.example.engine.VoxCpm2TtsEngine.resolveCloningDecision(
                unconsented.copy(rightsConsentConfirmed = true, voiceReferencePath = badRef.absolutePath)
            )
            assertEquals(com.example.engine.VoxCpm2CloningMode.NONE, badDecision.mode)
            assertEquals(null, badDecision.referenceWavPath)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyVoxCpm2Native48kHzResamplingToProjectSampleRates() {
        val sr48 = 48000
        val samples48 = ShortArray(sr48) { i ->
            (sin(2.0 * PI * 300.0 * (i.toDouble() / sr48)) * 14000).toInt().toShort()
        }
        val pcm48 = PcmAudioBuffer(samples48, sr48, 1)

        val resampled24 = AudioDspEngine.resampleMono(pcm48, 24000)
        assertEquals(24000, resampled24.sampleRateHz)
        assertTrue("Resampled 24 kHz duration should stay ~1000 ms, got ${resampled24.durationMs}", kotlin.math.abs(resampled24.durationMs - 1000L) <= 10L)
        assertTrue("Resampled 24 kHz audio must remain audible", AudioDspEngine.computePeakDbfs(resampled24) > -15f)

        val resampled441 = AudioDspEngine.resampleMono(pcm48, 44100)
        assertEquals(44100, resampled441.sampleRateHz)
        assertTrue("Resampled 44.1 kHz duration should stay ~1000 ms, got ${resampled441.durationMs}", kotlin.math.abs(resampled441.durationMs - 1000L) <= 10L)
        assertTrue("Resampled 44.1 kHz audio must remain audible", AudioDspEngine.computePeakDbfs(resampled441) > -15f)
    }
}



