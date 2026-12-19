package app.marvis.gateway

import app.marvis.gateway.marvis.MarvisAuth
import app.marvis.gateway.marvis.MemoryQimeiCache
import app.marvis.gateway.marvis.QimeiCodec
import app.marvis.gateway.marvis.SnowflakeQimeiProvider
import app.marvis.gateway.marvis.QimeiConfig
import app.marvis.gateway.marvis.RequestIdentity
import app.marvis.gateway.marvis.toHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备指纹对拍：QIMEI 报文必须与社区参考实现（Python / JS）逐字节一致，
 * bus_info 的字段顺序与 id 形状必须与官方客户端一致。
 *
 * 向量由 `magpie-marvis-2api` 的 `qimei-*.mjs` 用固定随机量生成。
 */
class FingerprintTest {

    private val config = QimeiConfig()
    private val mac = "02a1b2c3d4e5f6"
    private val guid = "84B0A463194B87CBB0995CBF7F891DCB"
    private val key = hex("000102030405060708090a0b0c0d0e0f")
    private val iv = hex("101112131415161718191a1b1c1d1e1f")
    private val nonce = hex("2021222324252627")

    @Test
    fun `bus info keeps the client field order`() {
        val identity = RequestIdentity.fresh("deepseek-v4-pro-external")
        val busInfo = identity.busInfo("OPENID123")
        assertEquals(
            "marvisAgentTag=main" +
                "&marvisConversationID=${identity.conversationId}" +
                "&marvisResponseID=${identity.responseId}" +
                "&marvisScene=agent_chat" +
                "&model=deepseek-v4-pro-external" +
                "&nonce=${identity.nonce}" +
                "&originOpenID=OPENID123",
            busInfo,
        )
        assertTrue(identity.conversationId.matches(Regex("^conv_[0-9a-f]{32}$")))
        assertTrue(identity.responseId.matches(Regex("^resp_[0-9a-f]{32}$")))
        assertTrue(identity.nonce.isNotEmpty())
    }

    @Test
    fun `rotating the device changes the mac and drops the cached qimei`() {
        val cache = MemoryQimeiCache()
        val openid = "OPENID123"
        val before = SnowflakeQimeiProvider.macForOpenid(openid, cache.epoch(openid))
        // epoch 0 必须与历史算法一致：老账号升级后不被动换设备
        assertEquals(before, SnowflakeQimeiProvider.macForOpenid(openid))
        cache.put(openid, "ae4d11adae8bf584ed1aed8730001911ac06")

        MarvisAuth(qimeiCache = cache).rotateDevice(openid)

        assertEquals(null, cache.get(openid))
        assertEquals(1, cache.epoch(openid))
        assertNotEquals(before, SnowflakeQimeiProvider.macForOpenid(openid, cache.epoch(openid)))
    }

    @Test
    fun `qimei header and device encoding match reference`() {
        assertEquals(HEADER_HEX, QimeiCodec.encodeHeader(header()).toHex())
        assertEquals(DEVICE_HEX, QimeiCodec.encodeDevicePayload(device()).toHex())
    }

    @Test
    fun `qimei inner frame and packet match reference`() {
        val inner = QimeiCodec.encodeInnerFrame(
            header = QimeiCodec.encodeHeader(header()),
            body = QimeiCodec.encodeDevicePayload(device()),
            version = config.innerVersion,
            key = hex(config.innerKeyHex),
        )
        assertEquals(INNER_HEX, inner.toHex())

        val packet = QimeiCodec.encodePacket(
            inner,
            QimeiCodec.PacketOptions(
                appKey = config.appKey,
                rsaPublicKeyPem = config.rsaPublicKeyPem,
                key = key,
                iv = iv,
                nonce = nonce,
                timestampMs = 1_794_924_501_123L,
                ticks100ns = 17_949_245_011_234_567L,
                signingVersion = config.signingVersion,
                seed8 = hex(config.seed8Hex),
                tail4 = hex(config.tail4Hex),
                signingEnabled = config.signingEnabled,
                rsaPadding = ByteArray(221) { ((it % 250) + 1).toByte() },
            ),
        )
        assertEquals(PACKET, String(packet, Charsets.UTF_8))
    }

    @Test
    fun `qimei response decodes to qimei36`() {
        val qimei36 = QimeiCodec.decodeResponse(ENVELOPE, key, iv)
        assertEquals("ae4d11adae8bf584ed1aed8730001911ac06", qimei36)
    }

    private fun header(): Map<Int, Any> {
        val header = LinkedHashMap<Int, Any>()
        for (number in 1..13) header[number] = ByteArray(0)
        for ((key, value) in config.header) header[key.toInt()] = value.toByteArray(Charsets.UTF_8)
        header[1] = 1
        header[2] = "17949245011230011223344556677".toByteArray(Charsets.US_ASCII)
        header[3] = 3
        header[4] = config.appKey.toByteArray(Charsets.US_ASCII)
        header[5] = "5.1.4.2".toByteArray(Charsets.US_ASCII)
        header[6] = config.appVersion.toByteArray(Charsets.US_ASCII)
        header[8] = guid.toByteArray(Charsets.US_ASCII)
        header[9] = ByteArray(0)
        header[13] = 1
        return header
    }

    private fun device(): Map<Int, Any> {
        val device = LinkedHashMap<Int, Any>()
        for ((key, value) in config.device) {
            val number = key.toInt()
            device[number] = if (number == 49 || number == 53) value.toInt() else value.toByteArray(Charsets.UTF_8)
        }
        device[20] = mac.toByteArray(Charsets.US_ASCII)
        device[32] = guid.toByteArray(Charsets.US_ASCII)
        device[42] = "Synthetic Ethernet Adapter,6,$mac;".toByteArray(Charsets.US_ASCII)
        return device
    }

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private companion object {
        const val HEADER_HEX =
            "0801121d3137393439323435303131323330303131323233333434353536363737180322103057494e3036593036444b563149" +
                "55512a07352e312e342e32320c312e36302e333430302e33353a2157696e646f777320313120456e74657270726973652c6c" +
                "6576656c203232363331422038344230413436333139344238374342423039393543424637463839314443424a005220303030" +
                "30303030303030303030303030303030303030303030303030303030305a0a4d61727669732e65786562056e65745f306801"

        const val DEVICE_HEX =
            "a2010e3032613162326333643465356636c20127496e74656c28522920436f726528544d292069372d393730302043505520" +
                "4020332e303047487aca0110424645424642464630303039303645448202203834423041343633313934423837434242303939" +
                "354342463746383931444342d2022c53796e7468657469632045746865726e657420416461707465722c362c30326131623263" +
                "336434653566363b880300a80300b203157b22433a223a22305f31323334616263645f30227dba03157b2230223a2253796e74" +
                "686574696320535344227dc2031d7b3031323334353637383961626364656630313233343536373839617dca0322433a237b30" +
                "31323334353637383961626364656630313233343536373839617d2330"

        const val INNER_HEX =
            "0300000001e01bac133ce5638c2e80" +
                "41be5e78b91a345b7358bbcfbe2ad2e0456d533625c6a1852a6967541ed38d63ffc2b0f759142237c936de8d2e21341225e9a" +
                "1f734791eb0162cf1b0ca6f609ad1e516bbfd444eb83613b5d88b77d005913f6c593f849975aceec0b0dfb23f6cfc154208f" +
                "9cc7bf531246f01abc19205008ffe5aa43d9ad8c20a65216f89a3bc04d7f4ff4ec01fb21b2f45e7c5f4a708020cd860a51abe" +
                "81cfddca620a2ac99e7a0c7990713747dc217323721a7747def7654563403ff8d02cc7fffa3a5ebf00e25b3e54ed33e381d0" +
                "6800d705fc3f74d5911507011789ef62cebcb3aa9af29ba696a9506e92dcf6943881a4d88da833d4319e864b90d12b1ce6a3" +
                "37c3d279e9b60614e9c9bec150550c3d0b99ea1449ed97f65f01cf603b287aff16eace36cee246a4947a5b943cfbd4c979629" +
                "25597a921a171736c13ac5e16fdff1ad575cc6d0babdbe5465f46e570b849cf0dc295d5612b0d8647769c1097f25ddd8dba36" +
                "af2965631d459823cb0b413892dedcc624edd5702df4f09805909adc859bcf57dcdbada5f7cb5a31f9001b0049a494f8babe" +
                "a9429b031fbb402a5cfe5c1eeb95d57d6d1246423edfdfeeff493ae2ce3ca008fda99fc2ab1df7ac3b33ab30454e40a88cbe" +
                "e03fc64830c02e4977a4061508c0d77b2080a864ea203cae738f6b7bf2a3cd9ce7da"

        const val PACKET =
            """{"cpt":"1","ext":"{\"app_key\":\"0WIN06Y06DKV1IUQ\"}","ky":"jcP8x8Wqr6t0CCdtsCcwj4IN2TfDZyw0vmHlHg8x""" +
                """jeccwL2phlQMcqEdH\/4qhm61731u+p0qZUbwBMjgGY+LXE6Yw2skYV4Dgs+kT3gMFbACsool20qdV0\/CLES9VBeSZ""" +
                """kNCByPSwpMuwE8+PUyOfNhwIdRcR1LYgF\/1xv5oq06d7suj05kCI3LVDEDXBdmIVXeOgXok8J+z3rtkN5PKDjI893""" +
                """r76g+DfbuRCRs7FDqWxBCddu25VsaEWjDtC4jp4kym7IYzo2GcQZr+dZ8\/m3cC7Mnh10k4xG6y12zSIcJWC59ixB""" +
                """feYFLABDvBBrH9R7pTJM5mikXKoa8xTLdCFg==","nn":"2021222324252627","pms":"A\/jQK+XuoYhdN0Ckq8VELtGF""" +
                """fHuwpDebEbWvLbqkoHClrcmKaHdDYm4hVLV6yYX4PwyvPRFgN+iL\/kwCPH\/R+rWU7EF\/6U95c0AxYxk2GxMlsFyp1""" +
                """J4WpV9gujq7QD\/TIsieMnvS98tnQElvV+dQjPV6y62ZEktJ2YkZ0sCULjDfNHVldXnvllmMffkGmlrra9H3oKtcm""" +
                """zLxjOm1rggAF2V+PkaJlujZx+hEyxKQN+j8HUy6DVBJ7d3vp1ux3Gbj958U2YFqLLTmMAAhKV2xYb5kFseoM2xD""" +
                """R8GoK9pmClp5+5bSKON69P4ES3WNde\/nwlHRFbS3d2fBzQJsB2kswLXGUbolE\/KnbGaE71Csup2e0x7yKLhHxM+U""" +
                """\/YeWnFeh+I5SjqiwpFX643cqWyKNNGI8abnajGA6NEFS\/HxUJxCeoZqqjZYLQ8qhagIpv3qdo+wwq8vJGYomwJ""" +
                """JMqiUUMRKRpSnAIeURezKkXIINMZb9elQHg5JO3Z+2V5VDeJuQPb8ohxXUW4eojTcjrtuUbOTrP+LYsvXomueg\/""" +
                """gwC8uh4Ps4krMplXrv6OaEP8DbZx1hXr4TNgbyPTIrPEImuIj4wfshAsuUh\/Vi9Iv9ZFw7TFasv0t1bq8vKURWO""" +
                """AJ4CCZmYNr0ZtkCHTLvILGvJsagu+7sS2TRH4sG\/nqP8zzU=","sn":"4c438510e6030001e240f8b8f0cbcec52693""" +
                """3df93e20ec79b6640000000000000000","tm":"1794924501123"}"""

        const val ENVELOPE =
            """{"code":"0","data":"OwZpNyqTJONQ4nwonubLCZyfRb+PaBMZ6SmR1IhQccPOJHCSlRvTHyuVCDAmG06M"}"""
    }
}
