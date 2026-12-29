package cn.spw.kugou.lite.sidecar

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecognizeApiTest {

    private fun pcm16(vararg samples: Short): ByteArray {
        val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { buf.putShort(it) }
        return buf.array()
    }

    @Test
    fun computeMaxAmplitudeFindsLargestAbsSample() {
        val data = pcm16(10, -250, 120, 0)
        assertEquals(250, RecognizeApi.computeMaxAmplitude(data))
        assertEquals(0, RecognizeApi.computeMaxAmplitude(ByteArray(0)))
    }

    @Test
    fun downsampleHalvesLengthFor16kTo8k() {
        val input = pcm16(*ShortArray(160) { 1000 })
        val out = RecognizeApi.downsamplePcm(input, fromHz = 16000, toHz = 8000)
        assertEquals(input.size / 2, out.size)
        val first = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        assertEquals(1000, first)
    }

    @Test
    fun normalizeGainBoostsQuietSignalAndRemovesDc() {
        val quiet = pcm16(200, 100, 0, 100) // dc=100, ac=[100,0,-100,0]
        val out = RecognizeApi.normalizeGain(quiet, targetAmplitude = 20000)
        val maxAmp = RecognizeApi.computeMaxAmplitude(out)
        assertTrue(maxAmp in 19900..20100, "expected ~20000, got $maxAmp")
    }

    @Test
    fun parseMatchResponseSupportsListAndObjectShapes() {
        val rawArray = """
            {"status":1,"data":[
              {"songname":"晴天","singername":"周杰伦","album_name":"叶惠美","hash":"abc123","duration":269}
            ]}
        """.trimIndent()
        val songs = RecognizeApi.parseMatchResponse(JsonLite.parse(rawArray))
        assertEquals(1, songs.size)
        assertEquals("晴天", songs[0].title)
        assertEquals("周杰伦", songs[0].singer)
        assertEquals("叶惠美", songs[0].albumName)
        assertEquals("abc123", songs[0].hash)
        assertEquals(269, songs[0].durationSec)
    }

    @Test
    fun parseMatchResponseSkipsEntriesWithoutHashOrAudioId() {
        val raw = """{"status":1,"data":[{"songname":"","singername":"未知"}]}"""
        val songs = RecognizeApi.parseMatchResponse(JsonLite.parse(raw))
        assertTrue(songs.isEmpty())
    }

    @Test
    fun parseMatchResponseExtractsImgurlAndTransParamUnionCover() {
        val raw = """
            {"status":1,"data":[
              {"song_name":"A","singer_name":"B","FileHash":"H1","MixSongID":"M1","imgurl":"http://img/{size}/a.jpg"},
              {"SongName":"C","SingerName":"D","album_audio_id":"999","trans_param":{"union_cover":"http://u/{size}/c.jpg"}}
            ]}
        """.trimIndent()
        val songs = RecognizeApi.parseMatchResponse(JsonLite.parse(raw))
        assertEquals(2, songs.size)
        assertEquals("H1", songs[0].hash)
        assertEquals("M1", songs[0].albumAudioId)
        assertEquals("http://img/480/a.jpg", songs[0].imageUrl)
        assertEquals("999", songs[1].albumAudioId)
        assertEquals("http://u/480/c.jpg", songs[1].imageUrl)
    }

    @Test
    fun mergeRecognizedWithSearchFillsMissingHashCoverDuration() {
        val rec = Song(
            fileName = "Alstroemeria Records - Bad Apple!!",
            title = "Bad Apple!!",
            singer = "Alstroemeria Records",
            hash = "",
            durationSec = 0,
            imageUrl = null,
            fileSize = 0L,
            payType = 0,
            albumName = null,
            albumAudioId = "131456884",
        )
        val matched = Song(
            fileName = "Alstroemeria Records - Bad Apple!!",
            title = "Bad Apple!!",
            singer = "Alstroemeria Records",
            hash = "B3D5D7D3A140628D1605BD392467E348",
            durationSec = 319,
            imageUrl = "http://imge.kugou.com/stdmusic/480/cover.jpg",
            fileSize = 40_000_000L,
            payType = 0,
            albumName = "Lovelight",
            albumAudioId = "131456884",
            albumId = "555",
        )
        val merged = RecognizeApi.mergeRecognizedWithSearch(rec, matched)
        assertEquals("B3D5D7D3A140628D1605BD392467E348", merged.hash)
        assertEquals(319, merged.durationSec)
        assertEquals("http://imge.kugou.com/stdmusic/480/cover.jpg", merged.imageUrl)
        assertEquals("Lovelight", merged.albumName)
        assertEquals("555", merged.albumId)
    }
}
