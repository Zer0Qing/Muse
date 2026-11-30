package io.zer0.muse.tools

import io.zer0.muse.data.card.CardTemplate
import io.zer0.muse.data.card.StructuredCard

/**
 * show_card 工具。
 *
 * Agent 生成 HTML/SVG 卡片内容，在对话中内联渲染；实际渲染由 UI 侧的卡片渲染器处理。
 *
 * ## 卡片身份归属
 *
 * 工具不自造一次性 id。卡片的身份是**承载它的那条消息的 id**，由宿主在调用时注入，
 * 并在执行回执中作为 `card_id` 返回给模型；卡片脚本通过只读的 `window.muse.cardId` 读取。
 *
 * 这里曾有过一个自己生成的一次性 id（`c_<ts>_<seq>`）并把它当作数据绑定的 key，
 * 结果是两端各存一个 id：卡片按消息 id 去查、工具按 `c_xxx` 去写，
 * 读到的永远是 null，而且不报错。身份只能有一个来源。
 */
object ShowCardTool {

    /**
     * 解析 `update_card_data` 的目标卡片 id。
     *
     * 模型省略 card_id 时指向**当前这条助手消息**上的卡片：它刚 show_card 完，
     * 手上唯一确定的就是「这一条」，而不是一个它从未见过的 id。
     * 显式给了就以它为准（改之前某条消息里的卡片），校验交给调用方。
     *
     * 抽成纯函数是为了能单测：这段逻辑嵌在工具注册的 lambda 里时不可达。
     */
    internal fun resolveCardTarget(requested: String?, contextMessageId: String?): String =
        requested?.trim().orEmpty().ifBlank { contextMessageId?.trim().orEmpty() }

    fun toolDef() = ToolRegistry.ToolDef(
        name = "show_card",
        description = "展示交互卡片。对比和待办优先用模板：传 title、template、data（JSON 字符串），省略 code 和 height。" +
            "comparison: {\"options\":[\"A\",\"B\"],\"rows\":[{\"label\":\"价格\",\"values\":[\"免费\",\"付费\"]}]}，2–4 个选项、1–12 行。" +
            "checklist: {\"items\":[{\"id\":\"book\",\"label\":\"订票\",\"detail\":\"可选说明\"}]}，1–50 项；" +
            "更新时，同一项保留原 id，新增项用新 id，勾选状态由用户保存。两种模板都可传 summary。" +
            "自定义图表、仪表盘或表单可传 HTML/SVG 片段。" +
            "【规范】仅传内容片段，禁 DOCTYPE/html/head/body 与外链，竖屏优先，右上角 100×40 留空。" +
            "外框 <div class=\"m-shell\">，用宿主 .m-*（.m-stack/.m-split/.m-panel/.m-metrics/.m-table/.m-badge/.m-button/.m-input）" +
            "与 --muse-*（--muse-fg/--muted/--surface/--border/--accent/--good/--warn/--danger）。" +
            "【图表/交互】勿手绘 SVG 图，用 window.MuseCharts.render(el,{kind,labels,series,unit})。" +
            "优先 data-m-invoke；脚本用 addEventListener（禁 onclick），先查 window.muse.capabilities().emit==='available' " +
            "再触发 window.muse.send(summary,state)（仅用户点击触发）。" +
            "【卡内静默多轮互动】凡涉及五子棋/象棋/卡牌/猜词/刷题等需与 AI 连续回合互动的卡片，先查 capabilities().ask==='available'，" +
            "用 await window.muse.ask({prompt,state,responseFormat:'json'}) 在后台静默向助手请求下一步动作与短评，并用 window.muse.saveState(state) 持久化进度，" +
            "严禁每一步都用 window.muse.send 往聊天记录刷屏；仅在一局结束或用户主动点分享/提交时才用 send(summary,state) 发简短战报。" +
            "【数据/高度】用 window.muse.cardId / getJSON() / data.onChange(fn)；后续 update_card_data(card_id,data_json) 更新。" +
            "height 支持 \"auto\"（默认）、固定 dp（如 \"520\"）或比例（\"16:9\"）。",
        parameters = mapOf(
            "title" to "Required. A short user-facing title.",
            "template" to "Optional. comparison or checklist. Provide structured data and omit code.",
            "code" to "Required unless template is set. HTML or SVG fragment rooted in <div class=\"m-shell\"> using host .m-* classes and " +
                "--muse-* CSS variables; no inline JS handlers (onclick etc.).",
            "data" to "JSON text containing an object for templates. Custom HTML/SVG can read optional data via window.muse.getData().",
            "height" to "Optional. Card height: \"auto\" (fit content, default), " +
                "\"520\" or \"520dp\" (fixed dp, content scrolls inside), or \"16:9\" (aspect ratio). " +
                "Prefer giving an explicit size for dashboards and multi-row layouts — " +
                "content-fit measurement underestimates async content.",
        ),
        required = setOf("title"),
        category = "built-in",
        // v2.6.10: 卡片是纯展示动作,渲染在沙盒 WebView 里,无设备副作用。
        // 归 SAFE 后不再逐次审批 —— 否则 ASK 模式下每张卡都等用户点同意,
        // 30 秒超时即自动拒绝,用户感知就是"卡片生成不了"。
        riskLevel = ToolRiskLevel.SAFE,
    )

    /**
     * 校验参数并给出一句执行摘要。
     *
     * 卡片的 `data` 参数不需要在这里落盘：渲染层会从工具参数里把它原样取出并内联注入
     * （见 `parseShowCardArgs` → `inlineCardData`），那条路径不依赖任何 id 约定。
     * 后续更新由 `update_card_data` 按消息 id 写入，卡片用 `window.muse.data.onChange`
     * 订阅即可。
     *
     * @param messageId 承载这张卡的消息 id，由宿主注入。回执里会把它告诉模型：
     *   模型自己要更新这张卡时，需要一个能指名它的 id，而它无法从其他地方得知。
     */
    fun execute(args: Map<String, String>, messageId: String? = null): String {
        val title = args["title"]?.trim()
            ?: return "Error: title parameter is required."
        val idNote = messageId?.takeIf { it.isNotBlank() }
            ?.let { " Card bound to message $it; pass it as card_id to update this card later." }
            .orEmpty()
        val templateName = args["template"]?.trim()?.takeIf { it.isNotEmpty() }
        if (templateName != null) {
            val template = CardTemplate.fromName(templateName)
                ?: return "Error: template must be comparison or checklist."
            if (!args["code"].isNullOrBlank()) return "Error: omit code when using a template."
            if (StructuredCard.supportedData(template, args["data"], title) == null) {
                return "Error: invalid ${template.toolName} data. Supply a title and the fields described in the tool schema."
            }
            return "Card '$title' prepared for display.$idNote"
        }
        val code = args["code"]?.trim()
            ?: return "Error: code parameter is required."
        if (title.isEmpty() || code.isEmpty()) {
            return "Error: title and code cannot be empty."
        }
        val data = args["data"]
        val dataNote = if (data.isNullOrBlank()) "" else " Bound data: ${data.length} chars."
        val height = args["height"]?.trim()
        val heightNote = if (height.isNullOrBlank() || height == "auto") "" else " Height: $height."
        return "Card '$title' rendered. Code length: ${code.length} chars.$dataNote$heightNote$idNote"
    }
}
