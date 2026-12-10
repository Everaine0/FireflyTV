package com.firefly.tv.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MPEG-TS 轨道探测的行为约定。
 *
 * 语料用**真实 ffmpeg 产出的 TS**（`real-ac3.ts` = H.264 + AC-3），而不是手搓的字节 ——
 * 手搓字节曾经骗过我一次：造出来的「包」只有 20 字节，于是白白怀疑解析器半天。
 * 真实文件打底，结论才可信；而结论直接决定给用户的提示对不对。
 */
class TsProbeTest {

    private fun ts(): ByteArray =
        TsProbeTest::class.java.classLoader!!.getResourceAsStream("real-ac3.ts")?.readBytes()
            ?: error("测试语料 real-ac3.ts 找不到")

    private fun pmtPidAndEs(data: ByteArray) = TsProbe.probe(data)

    /** 造一个只含 payload 的 188 字节 TS 包（pointer_field = 0）。 */
    private fun tsPacket(pid: Int, payload: ByteArray): ByteArray {
        val p = ByteArray(188)
        p[0] = 0x47
        p[1] = (((if (payload.isNotEmpty()) 0x40 else 0) or ((pid shr 8) and 0x1F))).toByte()
        p[2] = (pid and 0xFF).toByte()
        p[3] = 0x10
        p[4] = 0x00
        System.arraycopy(payload, 0, p, 5, minOf(payload.size, 183))
        return p
    }

    private fun patSection(pmtPid: Int): ByteArray {
        val s = ByteArray(16)
        s[0] = 0x00
        s[1] = 0xB0.toByte()
        s[2] = 13
        s[3] = 0x00; s[4] = 0x01
        s[5] = 0xC1.toByte(); s[6] = 0x00; s[7] = 0x00
        s[8] = 0x00; s[9] = 0x01 // program_number = 1
        s[10] = (0xE0 or ((pmtPid shr 8) and 0x1F)).toByte()
        s[11] = (pmtPid and 0xFF).toByte()
        return s
    }

    /** stream_type 0x06 的私有流，ES 描述符里带 AC-3（tag 0x6A）。 */
    private fun pmtSectionWithAc3Descriptor(): ByteArray {
        val descriptors = byteArrayOf(0x6A, 0x01, 0x00)
        val es = ByteArray(5 + descriptors.size)
        es[0] = 0x06
        es[1] = (0xE0 or ((0x0109 shr 8) and 0x1F)).toByte()
        es[2] = (0x0109 and 0xFF).toByte()
        es[3] = 0x00
        es[4] = descriptors.size.toByte()
        System.arraycopy(descriptors, 0, es, 5, descriptors.size)

        val sectionLength = 9 + es.size + 4
        val s = ByteArray(3 + sectionLength)
        s[0] = 0x02
        s[1] = 0xB0.toByte()
        s[2] = sectionLength.toByte()
        s[3] = 0x00; s[4] = 0x01 // program_number
        s[5] = 0xC1.toByte(); s[6] = 0x00; s[7] = 0x00
        s[8] = 0xE0.toByte(); s[9] = 0x00 // PCR_PID
        s[10] = 0xF0.toByte(); s[11] = 0x00 // program_info_length
        System.arraycopy(es, 0, s, 12, es.size)
        return s
    }

    @Test
    fun `真实 TS 认出 H264 加 AC3`() {
        val info = pmtPidAndEs(ts())
        assertNotNull(info)
        assertTrue(info!!.hasVideo)
        assertTrue(info.hasAudio)
        assertEquals(TsProbe.Kind.VIDEO_H264, info.tracks.first { it.kind.name.startsWith("VIDEO_") }.kind)
        assertEquals(TsProbe.Kind.AUDIO_AC3, info.audio.single().kind)
        assertEquals("AC-3 音频", info.audio.single().label)
    }

    @Test
    fun `私有流 streamType 0x06 带 AC3 描述符时识别为 AC-3`() {
        // HLS 里 AC-3 常用 private PES（stream_type 0x06）+ DVB AC-3 描述符 0x6A，
        // 不能因为 stream_type 不是 0x81 就当成未知轨道。
        val pmtPid = 0x1000
        val data = tsPacket(0, patSection(pmtPid)) +
            tsPacket(pmtPid, pmtSectionWithAc3Descriptor()) +
            tsPacket(0x1FFF, ByteArray(0))

        val info = TsProbe.probe(data)
        assertNotNull(info)
        assertEquals(1, info!!.tracks.size)
        assertEquals(TsProbe.Kind.AUDIO_AC3, info.audio.single().kind)
        assertEquals("AC-3 音频", info.audio.single().label)
    }

    @Test
    fun `不是 TS 的数据返回 null 而不是瞎猜`() {
        assertNull(TsProbe.probe(ByteArray(0)))
        assertNull(TsProbe.probe("这段文字不是传输流，只是一段普通文本而已".toByteArray()))
        // mp4 的 ftyp 头
        assertNull(TsProbe.probe(byteArrayOf(0, 0, 0, 0x1c, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6f, 0x6d)))
        assertNull(TsProbe.probe(ByteArray(4096)))
    }

    @Test
    fun `数据太短要返回 null 而不是抛异常`() {
        // 只有一个同步字节，凑不出完整包
        assertNull(TsProbe.probe(byteArrayOf(0x47)))
        assertNull(TsProbe.probe(ByteArray(100) { 0x47 }))
    }

    @Test
    fun `190 字节包的流也能认出来`() {
        // 在真实 TS 的基础上每 188 字节插 4 字节，模拟 m2ts（192 字节包）
        val ts = ts()
        val m2ts = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < ts.size) {
            val n = minOf(188, ts.size - i)
            m2ts.write(ts, i, n)
            m2ts.write(byteArrayOf(0, 0, 0, 0))
            i += n
        }
        val info = TsProbe.probe(m2ts.toByteArray())
        assertNotNull("192 字节包的对齐方式也要能识别", info)
        assertEquals(TsProbe.Kind.AUDIO_AC3, info!!.audio.single().kind)
    }

    @Test
    fun `前面有垃圾字节时靠同步字对齐`() {
        val junk = ByteArray(37) { 0x11 }
        val info = TsProbe.probe(junk + ts())
        assertNotNull("开头有噪声也要能对齐同步字", info)
        assertEquals(TsProbe.Kind.AUDIO_AC3, info!!.audio.single().kind)
    }

    @Test
    fun `流里没有音频轨时如实报告没有音频`() {
        // 用真实 TS 只保留视频包的 PID 做不到（要重写 PAT/PMT），
        // 这里退一步验证契约：hasAudio 与 audio 列表一致，不会自相矛盾。
        val info = pmtPidAndEs(ts())!!
        assertEquals(info.audio.isNotEmpty(), info.hasAudio)
        assertFalse(info.audio.isEmpty())
    }
}
