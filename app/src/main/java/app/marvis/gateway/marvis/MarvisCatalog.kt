package app.marvis.gateway.marvis

/**
 * Marvis 模型目录与 magpie 兼容层。
 *
 * 上游的 `model` 是**槽位名**，不能直接填真实模型名。magpie 还会给 ID 加
 * `provider/` 前缀（例如 `marvis/hy4`），旧版本则持久化过数组下标 `"0"…"7"`。
 * 这里统一接受这些写法，再转成上游槽位。
 */
data class MarvisModel(
    val id: String,
    val slot: String,
    val context: Int = 1_000_000,
    val output: Int = 32_000,
    val vision: Boolean = false,
    val reasoning: Boolean = true,
)

object MarvisCatalog {
    /** 当前展示三条：新版 magpie 的防降级槽位、主槽位，以及线上接口实测可用的 Hy4。 */
    val models: List<MarvisModel> = listOf(
        MarvisModel(
            id = "deepseek-v4-1-flash-261017-antidowngrade",
            slot = "deepseek-v4-pro-external",
            vision = true,
        ),
        MarvisModel(
            id = "deepseek-v4.1-flash-1017",
            slot = "deepseek-v4.1-flash-external",
            vision = true,
        ),
        MarvisModel(id = "hy4", slot = "hy4"),
    )

    /** 老账号/旧槽位仍可手动填写，但不展示当前账号多半没权限的条目。 */
    private val legacyModels: List<MarvisModel> = listOf(
        MarvisModel("deepseek-v4-flash-ga-260731", "hy3-preview-agent"),
        MarvisModel("hy3", "hy3-preview-agent-real"),
        MarvisModel("claude-sonnet-4-6", "claude-sonnet-4-6", vision = true),
        MarvisModel("claude-opus-4-6", "claude-opus-4-6", vision = true),
        MarvisModel("gpt-5.4-2026-03-05", "gpt-5.4", vision = true),
        MarvisModel("hy-vision-2.0-instruct", "hunyuan-turbos-vision", 32_000, vision = true),
    )

    const val DEFAULT_SLOT = "deepseek-v4-pro-external"
    val defaultModel: MarvisModel get() = models.first()

    private val allModels = models + legacyModels
    private val byId = allModels.associateBy { it.id.lowercase() }
    private val bySlot = allModels.associateBy { it.slot.lowercase() }
    private val legacySlots = mapOf(
        "main-auto" to defaultModel,
        "deepseek-v4-1-flash-261017" to defaultModel,
        "deepseek-v4-pro-202606" to defaultModel,
        "deepseek-v4-1-flash-261017 (防降级)" to defaultModel,
    )
    private val byIndex = listOf(
        defaultModel,
        defaultModel,
        legacyModels[0],
        legacyModels[1],
        legacyModels[2],
        legacyModels[3],
        legacyModels[4],
        legacyModels[5],
    ).mapIndexed { index, model -> index.toString() to model }.toMap()

    /** 去掉 magpie 的 provider 前缀；其他 OpenAI 服务的 `openai/...` 不在本目录处理。 */
    fun withoutProvider(id: String?): String {
        val value = id?.trim().orEmpty()
        return if (value.startsWith("marvis/", ignoreCase = true)) value.substring(7) else value
    }

    fun find(id: String?): MarvisModel? {
        val key = withoutProvider(id).lowercase()
        if (key.isEmpty()) return null
        return byId[key] ?: bySlot[key] ?: legacySlots[key] ?: byIndex[key]
    }

    /** 任意客户端传来的 model → 上游槽位名。未知值去前缀后原样交给上游判定。 */
    fun canonical(id: String?): String {
        val key = withoutProvider(id)
        if (key.isEmpty()) return DEFAULT_SLOT
        return find(key)?.slot ?: key
    }

    fun displayName(id: String?): String = find(id)?.id ?: withoutProvider(id)
}