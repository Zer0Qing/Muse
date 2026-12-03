package io.zer0.muse.ui.markdown

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.common.markdown.FrontmatterParser
import io.zer0.muse.perf.MarkdownParseCache
import io.zer0.muse.tools.NativeChatDestination
import io.zer0.muse.ui.navigation.LocalNativeChatLinkOpener
import io.zer0.muse.ui.navigation.LocalNativeChatLinkSource
import io.zer0.muse.ui.chat.ChatScreen
import io.zer0.muse.ui.chat.MessageBubble
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.MuseTactileButton
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.screen.HtmlPreviewScreen
import io.zer0.muse.ui.theme.MuseElevation
import io.zer0.muse.ui.theme.MuseMarkdownRhythm
import io.zer0.muse.ui.theme.MuseMonoFontFamily
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

// L-MD15 修复: 行号 gutter 宽度计算常量(原先 10dp/16dp 硬编码在 CodeBlockView 内)
// 每位数字宽度 10dp,最小宽度 16dp(1 位数也保留对齐空间)
private const val GUTTER_CHAR_WIDTH_DP = 10
private const val GUTTER_MIN_WIDTH_DP = 16

// L2 修复: 行内格式正则提升为文件级 private val,避免每次 parseInline 调用重新编译
// 主正则: 链接 [text](url) 优先,其后才是 `code` / **bold** / *italic*
private val INLINE_REGEX = Regex(
    """\[(.+?)]\((.+?)\)|`(.+?)`|\*\*(.+?)\*\*|\*(.+?)\*""",
)

// L2 修复: [N] 引用编号正则 — 仅当 N 为正整数且非 [text](url) 形式
private val CITATION_REGEX = Regex("""\[(\d+)]""")

// v1.97: 纯文本 URL 自动识别(linkify 式自动链接)
// 匹配 http/https 开头的 URL,到空白/引号/括号/中文标点结束
// 尾部中文标点(。、,;!?」』)由二次清理排除
// v1.97 阶段二: internal 供单元测试覆盖边界用例(URL_AUTOLINK_REGEX 边界测试)
// v1.97 阶段二修正: 字符类移除 `:` 和 `?` — 这两个字符在 URL 主体中合法(端口 :8080 / query ?q=1),
// 排除会导致 URL 被截断。ASCII 句点 `.` 同理不排除(URL 内合法,如 example.com),句末标点
// 由调用处二次清理(此处保持简单字符类)。
// 注: `!` 保留排除(中文全角感叹号 ! 后接中文文本时不应纳入 URL)。
internal val URL_AUTOLINK_REGEX = Regex("""https?://[^\s<>"'`)\]】」』。、,;!]+""")

internal fun hasInlineMarkdownSyntax(text: String, hasCitations: Boolean = false): Boolean {
    if (URL_AUTOLINK_REGEX.containsMatchIn(text)) return true
    if (hasCitations && CITATION_REGEX.containsMatchIn(text)) return true
    if ('`' in text || '[' in text || ']' in text || '*' in text) return true
    return false
}

internal fun hasUrlAnnotations(annotatedText: AnnotatedString): Boolean =
    annotatedText.getStringAnnotations("URL", 0, annotatedText.length).isNotEmpty()

/**
 * 轻量 Markdown 渲染组件(自实现,不引入第三方库)。
 *
 * 支持:
 *  - 围栏代码块 ```(等宽字体 + 暖纸深色背景 + 横向滚动 + 行号 + 复制按钮 + 长代码折叠)
 *  - 标题 #/##/###(层级字号)
 *  - 行内代码 `...`(等宽 + 浅背景)
 *  - 粗体 **...** / 斜体 *...*
 *  - 链接 [...](...)(secondary 色 + 下划线)
 *  - 有序/无序列表(缩进 + 符号)
 *  - 引用 >(左侧色条)
 *  - 水平线 ---
 *
 * 不支持: 脚注/图片(表格已支持 — 见 TableView)。
 * v1.0.74 fix (前端审计 7): 原注释称"不支持表格"但文件内已有 TableView 渲染,注释修正。
 *
 * Phase 8.3 增强:
 *  - 代码块行号(左侧 gutter,等宽对齐)
 *  - 代码块复制按钮(右上角,Toast 反馈)
 *  - 代码块自动折叠(>30 行默认折叠,显示前 10 行 + "展开 N 行")
 */
@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = MaterialTheme.colorScheme.onBackground,
    citationUrls: List<String> = emptyList(),
    /**
     * v1.42: 流式消息标记。
     * 为 true 时跳过链接点击检测(pointerInput)与复杂布局优化,降低重组开销。
     *
     * v1.97 (P2): 流式时额外启用两项优化:
     *  1. 块数超过 [STREAMING_BLOCK_CAP] 时只渲染最后 [STREAMING_BLOCK_CAP] 个块,
     *     顶部用 "…" 占位(避免超长消息全量组合,Compose 重组成本随块数线性增长)。
     *  2. CodeBlock / Formula / Table / RichContentCard 降级为纯文本预览,
     *     跳过语法高亮 / LaTeX 渲染 / 表格布局 / SVG-HTML 渲染等重布局;
     *     流式结束后(isStreaming=false)恢复完整渲染。
     */
    isStreaming: Boolean = false,
    /**
     * v1.0.63: 消息多选模式时禁用链接点击检测,让点击整条消息都能进入选择。
     */
    disableLinks: Boolean = false,
    /**
     * v1.0.72: 长按非链接区域时的回调(气泡长按菜单)。
     *
     * MarkdownText 的 pointerInput 会消费所有长按事件(即使非链接区域),
     * 导致外层气泡的 combinedClickable onLongClick 收不到手势 → 长按消息弹不出菜单。
     * 传入此回调后,长按非链接区域会调用它而不是被静默吞掉。
     */
    onLongPressOutside: (() -> Unit)? = null,
    /**
     * HTML/SVG 代码块全屏预览回调。
     * 当用户点击 HTML/SVG 代码块右上角的"预览"图标时触发,
     * 参数为完整 HTML 源码(SVG 已包装为完整 HTML)。
     * 由 [MessageBubble] / [ChatScreen] 注入导航逻辑,跳转到 [HtmlPreviewScreen]。
     */
    onHtmlPreview: (String) -> Unit = {},
    /**
     * v1.0.92: 卡片回传动作回调(聊天场景注入;null 时卡片为纯渲染无脚本)。
     */
    onCardAction: ((CardAction) -> Unit)? = null,
    /**
     * v2.6.13: 卡片身份（聊天场景传消息 id）。
     *
     * 漏传的直接后果：正文里的 ```html / ```svg 卡片读不到 `window.muse.cardId`，
     * 于是 `getData()` 拿不到自己绑定的数据，`send()` 回传时也不带来源 ——
     * 表现为「卡片能渲染但交互是死的」，而且不报错。
     */
    cardId: String? = null,
    /**
     * v1.0.53: 是否渲染 frontmatter 封面(默认 false;文档详情页传 true)。
     * 聊天消息场景不渲染封面,保持现状。
     */
    renderCover: Boolean = false,
    /**
     * v1.0.53: 封面图片解析器(默认按 filesDir 相对路径解析;测试可注入)。
     * 返回 null 表示解析失败,降级为纯正文渲染。
     */
    coverResolver: ((String) -> File?)? = null,
) {
    // v1.0.53: frontmatter 封面 — renderCover=true 且有 cover 字段时,
    // 正文用 strip 后的文本解析,封面区渲染在正文上方。
    val coverFrontmatter = if (renderCover) FrontmatterParser.parse(text) else null
    val bodyText = if (coverFrontmatter != null) FrontmatterParser.strip(text) else text
    val coverFile: File? = if (coverFrontmatter?.cover != null) {
        resolveCoverFile(coverFrontmatter.cover, coverResolver)
    } else {
        null
    }

    // v1.101 (P9): 流式时把 parseMarkdown 移到后台线程,避免主线程高频正则解析。
    // 流式每 80ms 更新一次文本,原 remember(text) 会在主线程对全量文本(随消息增长
    // 可达数千字符)反复正则扫描,是流式卡顿的主要剩余瓶颈。
    // 用 produceState 在 Dispatchers.Default 解析:text 变化时取消旧协程、重启新协程,
    // value 保留上一次解析结果(流式时视觉上本就有 ~80ms 延迟,滞后一帧可接受)。
    // 非流式(历史消息)保持 remember(text) 同步解析,避免滚动入屏时闪空。
    //
    // A3 (v1.x): 流式路径改用 [IncrementalMarkdownParser]——只重扫追加的尾部,
    // 已稳定的头部块保持同一实例,Compose 重组时跳过这些块的重新组合;
    // 解析器实例以 remember 持有(无 key),消息完成/编辑后复用同一缓存,
    // 内容非纯追加时解析器内部自动回退全量。
    val allBlocks: List<MarkdownBlock> = if (isStreaming) {
        val parser = remember { IncrementalMarkdownParser() }
        val streamed by produceState<List<MarkdownBlock>>(emptyList(), bodyText, cardId) {
            delay(16)
            val parsed = withContext(Dispatchers.Default) { parser.parse(bodyText) }
            MarkdownParseCache.put(cardId, bodyText, parsed)
            value = parsed
        }
        streamed
    } else {
        // 非流式(历史消息):同步解析 + 进程级 LRU 命中。
        // 滚动卡顿的根因是 LazyColumn 滚出即销毁 composition,remember 随之失效,
        // 滚回来时全量重算;解析结果落到 [MarkdownParseCache] 后,滚出再滚回直接命中。
        // 首帧仍走同步解析,不改成 Dispatchers.Default:无缓存时先出一帧空的,再切到
        // 真实内容,本身就是一次高度跳变(滚动中比省下一次解析更刺眼)。
        // key 的 id 部分用 [cardId]:聊天场景它就是消息 id(msg.id.toString()),
        // 没传 cardId 的场景(文档预览等)退化成纯内容 hash。
        val cacheKey = remember(cardId, bodyText) { MarkdownParseCache.keyOf(cardId, bodyText) }
        remember(cacheKey) { MarkdownParseCache.getOrParse(cardId, bodyText) }
    }
    // v1.97 (P2): 流式 + 块数超阈值时只渲染尾部,降低 Compose 重组成本
    val truncated = isStreaming && allBlocks.size > STREAMING_BLOCK_CAP
    val blocks = if (truncated) allBlocks.takeLast(STREAMING_BLOCK_CAP) else allBlocks
    // 行内格式需要的主题色(@Composable 上下文读取,传给非 Composable 的 parseInline)
    // v1.97: URL 高亮色从 secondary 改为 primary(主题色),让链接更醒目
    val linkColor = MaterialTheme.colorScheme.primary
    val codeBgColor = MaterialTheme.colorScheme.surfaceVariant
    val quoteTextColor = MaterialTheme.colorScheme.onSurfaceVariant
    // Phase 8.4: 引用编号 [N] 颜色(用 secondary 突出,与超链接一致)
    val citationColor = MaterialTheme.colorScheme.secondary

    Column(modifier = modifier.fillMaxWidth()) {
        // v1.0.53: 封面区 — 16:5 横幅 + 底部渐变遮罩叠标题(仅文档场景)
        if (coverFile != null && coverFile.exists()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 5f)
                    .clip(MuseShapes.large),
            ) {
                AsyncImage(
                    model = coverFile,
                    contentDescription = coverFrontmatter?.title ?: stringResource(R.string.code_gap_markdown_cover),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                // 底部渐变遮罩 + 标题
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.6f)),
                            ),
                        ),
                    contentAlignment = Alignment.BottomStart,
                ) {
                    if (!coverFrontmatter?.title.isNullOrBlank()) {
                        Text(
                            // v1.0.74 fix (前端审计 7): 上层已判空,消除双重非空断言
                            text = coverFrontmatter?.title.orEmpty(),
                            style = MaterialTheme.typography.titleLarge,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
        // v1.97 (P2): 截断时顶部显示省略占位,提示用户上方内容已折叠(流式结束后恢复)
        if (truncated) {
            Text(
                text = "…",
                style = style,
                color = quoteTextColor,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(4.dp))
        }
        // L-MD16 说明: 此处用 forEachIndexed 而非 LazyColumn 渲染所有块。
        // 原因: MarkdownText 用于单条消息气泡内,单条消息的块数通常很少(几段文字 + 少量代码块),
        // 用普通 Column 的开销可接受。若改用 LazyColumn,会破坏气泡内嵌布局(高度自适应),
        // 且 LazyColumn 不能嵌套在非固定高度的父容器中(消息流本身已是 LazyColumn)。
        // v2.x 长文排版校准: 空行块不再各自渲染 Spacer,而是收敛成"它前面是否有段落空行"
        // 的一个布尔,由 [markdownBlockGap] 统一决定相邻块之间的垂直节奏(段落/区块/标题各档)。
        val renderedBlocks = remember(blocks) {
            val visible = ArrayList<Pair<MarkdownBlock, Boolean>>(blocks.size)
            var blankSeen = false
            blocks.forEach { block ->
                if (block is MarkdownBlock.Blank) {
                    blankSeen = true
                } else {
                    visible.add(block to blankSeen)
                    blankSeen = false
                }
            }
            visible
        }
        val globalBlockOffset = allBlocks.size - blocks.size
        renderedBlocks.forEachIndexed { idx, (block, blankBetween) ->
            key(globalBlockOffset + idx) {
                val gap = markdownBlockGap(renderedBlocks.getOrNull(idx - 1)?.first, block, blankBetween)
                if (gap > 0.dp) Spacer(Modifier.height(gap))
                when (block) {
                    is MarkdownBlock.Paragraph -> {
                        // Phase 8.5 修复: parseInline 用 remember 缓存,避免每次重组重新解析行内格式。
                        // 键包含 text + 所有颜色 + citationUrls,任一变化才重新解析。
                        val annotated = remember(block.text, color, linkColor, codeBgColor, citationUrls, citationColor) {
                            parseInline(block.text, color, linkColor, codeBgColor, citationUrls, citationColor)
                        }
                        if (isStreaming || disableLinks) {
                            // v1.42: 流式中直接用 Text 渲染,避免 LinkableText 的 pointerInput 随内容变化反复重建。
                            // v1.0.63: 多选模式下同样用 Text,保证点击消息本体可选中。
                            Text(
                                text = annotated,
                                style = style,
                                color = color,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinkableText(
                                annotatedText = annotated,
                                style = style,
                                modifier = Modifier.fillMaxWidth(),
                                onLongPressOutside = onLongPressOutside,
                            )
                        }
                    }

                    is MarkdownBlock.Heading -> {
                        // v2.x: 层级拉出清晰的 24 / 20 / 17 阶梯(此前 h1 与 h2 同为 20sp,层级塌陷);
                        // 上下留白交给 [markdownBlockGap](上大下小,标题贴近所引导的正文)。
                        val headingStyle = when (block.level) {
                            1 -> MaterialTheme.typography.headlineLarge
                            2 -> MaterialTheme.typography.titleLarge
                            3 -> MaterialTheme.typography.titleMedium
                            4 -> MaterialTheme.typography.titleSmall
                            else -> MaterialTheme.typography.labelLarge
                        }
                        val annotated = remember(block.text, color, linkColor, codeBgColor, citationUrls, citationColor) {
                            parseInline(block.text, color, linkColor, codeBgColor, citationUrls, citationColor)
                        }
                        // v2.x: 显式取主题正文墨色(此前未传 color,依赖 LocalContentColor 兜底)
                        val headingColor = MaterialTheme.colorScheme.onSurface
                        if (disableLinks) {
                            Text(
                                text = annotated,
                                style = headingStyle,
                                color = headingColor,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinkableText(
                                annotatedText = annotated,
                                style = headingStyle,
                                color = headingColor,
                                modifier = Modifier.fillMaxWidth(),
                                onLongPressOutside = onLongPressOutside,
                            )
                        }
                    }

                    is MarkdownBlock.CodeBlock -> {
                        val richLang = block.language?.lowercase()?.trim().orEmpty()
                        // v2.6.6: 生成式卡片渐进渲染 —— 流式期间也让 svg/html/chart 卡片出现，
                        // 而不是降级为纯文本（对齐 Intelligent UI 的“边生成边渲染”）。
                        // 内容太短时不渲染（避免半句 HTML 闪一下）；卡片内部按长度节流重绘。
                        val canProgressiveCard =
                            richLang in setOf("svg", "html", "chart") &&
                                block.code.length >= ProgressiveCard.MIN_CHARS
                        if (canProgressiveCard) {
                            RichContentCard(
                                language = richLang,
                                content = block.code,
                                onHtmlPreview = onHtmlPreview,
                                onCardAction = onCardAction,
                                cardId = cardId,
                                progressive = isStreaming,
                            )
                        } else if (isStreaming) {
                            // v1.97 (P2): 非卡片代码块流式期间降级为纯文本预览
                            StreamingCodePreview(block, style, codeBgColor)
                        } else {
                            // v0.48: 富媒体代码块(svg/html/chart)用 RichContentCard 渲染,其余走 CodeBlockView
                            when {
                                richLang == "card" -> {
                                    val dataCard = remember(block.code) { DataCardParser.parseJson(block.code) }
                                    if (dataCard != null) {
                                        DataCardRenderer(card = dataCard)
                                    } else {
                                        CodeBlockView(block)
                                    }
                                }
                                isMermaidCodeBlock(block.language, block.code) -> RichContentCard(
                                    language = "mermaid",
                                    content = block.code,
                                    onHtmlPreview = onHtmlPreview,
                                    onCardAction = onCardAction,
                                    cardId = cardId,
                                )
                                isPlantUmlCodeBlock(block.language, block.code) -> PlantUmlBlock(code = block.code)
                                richLang in setOf("svg", "html", "chart") ->
                                    RichContentCard(
                                        language = richLang,
                                        content = block.code,
                                        onHtmlPreview = onHtmlPreview,
                                        onCardAction = onCardAction,
                                        cardId = cardId,
                                    )
                                else -> CodeBlockView(block)
                            }
                        }
                    }

                    is MarkdownBlock.ListItem -> ListItemView(block, style, color, linkColor, codeBgColor, citationUrls, citationColor)

                    is MarkdownBlock.Quote -> QuoteView(
                        block,
                        style,
                        color,
                        linkColor,
                        codeBgColor,
                        quoteTextColor,
                        citationUrls,
                        citationColor,
                    )

                    // Phase 8.6: LaTeX 公式块(JLatexMath 渲染)
                    // v1.97 (P2): 流式期间降级为纯文本,跳过 JLatexMath 渲染(重布局)
                    is MarkdownBlock.Formula -> {
                        if (isStreaming) {
                            Text(
                                text = block.latex,
                                style = style.copy(fontFamily = MuseMonoFontFamily),
                                color = quoteTextColor,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            FormulaView(block.latex)
                        }
                    }

                    // v1.97: Markdown 表格
                    // v1.97 (P2): 流式期间降级为纯文本预览,跳过 TableView 布局
                    is MarkdownBlock.Table -> {
                        if (isStreaming) {
                            val plain = buildString {
                                appendLine(block.headers.joinToString(" | "))
                                block.rows.forEach { appendLine(it.joinToString(" | ")) }
                            }
                            Text(
                                text = plain,
                                style = style.copy(fontFamily = MuseMonoFontFamily),
                                color = quoteTextColor,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            TableView(
                                table = block,
                                baseColor = color,
                                linkColor = linkColor,
                                codeBgColor = codeBgColor,
                                citationUrls = citationUrls,
                                citationColor = citationColor,
                            )
                        }
                    }

                    MarkdownBlock.Divider -> {
                        // v2.x: 线色与线宽对齐 MuseDivider(设置页同款发丝线),上下节奏由块间距函数给。
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.13f),
                            thickness = MusePaddings.dividerThickness,
                        )
                    }

                    // 空行块已在 renderedBlocks 阶段合并(只贡献"前一块与当前块之间是否有空行"),
                    // 这里保留分支仅为满足 sealed when 的穷尽性,不会真正渲染。
                    MarkdownBlock.Blank -> Unit
                }
            }
        }
    }
}

/**
 * v2.x 长文排版: 是否为"结构块" —— 与正文拉开对比的独立区块
 * (代码 / 表格 / 引用 / 公式 / 分隔线)。
 */
private fun isStructuralBlock(block: MarkdownBlock): Boolean = when (block) {
    is MarkdownBlock.CodeBlock,
    is MarkdownBlock.Table,
    is MarkdownBlock.Quote,
    is MarkdownBlock.Formula,
    MarkdownBlock.Divider,
    -> true
    else -> false
}

/**
 * v2.x 长文排版: 相邻可见块之间的垂直节奏(Dp)。
 *
 * 纯函数,便于单测覆盖。规则优先级(上→下):
 *  1. 首块不留白;
 *  2. 当前块是标题 → [MuseMarkdownRhythm.headingSpaceAbove];
 *  3. 前一块是标题 → [MuseMarkdownRhythm.headingSpaceBelow](上大下小,标题贴近正文);
 *  4. 相邻列表项 → [MuseMarkdownRhythm.listItemGap](即便原文条间夹空行也保持紧凑);
 *  5. 任一侧是结构块 → [MuseMarkdownRhythm.blockGap];
 *  6. 原文有空行 → [MuseMarkdownRhythm.paragraphGap];
 *  7. 同段落的软换行 → 0。
 */
internal fun markdownBlockGap(prev: MarkdownBlock?, current: MarkdownBlock, blankBetween: Boolean): Dp = when {
    prev == null -> 0.dp
    current is MarkdownBlock.Heading -> MuseMarkdownRhythm.headingSpaceAbove
    prev is MarkdownBlock.Heading -> MuseMarkdownRhythm.headingSpaceBelow
    prev is MarkdownBlock.ListItem && current is MarkdownBlock.ListItem -> MuseMarkdownRhythm.listItemGap
    isStructuralBlock(prev) || isStructuralBlock(current) -> MuseMarkdownRhythm.blockGap
    blankBetween -> MuseMarkdownRhythm.paragraphGap
    else -> 0.dp
}

/**
 * v1.97 (P2): 流式期间代码块的轻量预览 — 纯等宽文本 + 暖纸深色背景,无行号/复制/折叠/高亮。
 * 流式结束后由 [CodeBlockView] 接管完整渲染。
 */
@Composable
private fun StreamingCodePreview(block: MarkdownBlock.CodeBlock, style: TextStyle, codeBgColor: Color) {
    Surface(
        color = codeBgColor,
        // v2.x: 代码块圆角对齐设计稿"代码块=12dp"档(原 8dp 与行内代码同级,块感不足)
        shape = MuseShapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = block.code,
            style = style.copy(fontFamily = MuseMonoFontFamily),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(MuseMarkdownRhythm.blockInner)
                .fillMaxWidth(),
        )
    }
}

/**
 * v1.97 (P2): 流式期间 MarkdownText 渲染的块数上限。
 * 超过此值时只渲染最后 [STREAMING_BLOCK_CAP] 个块,顶部用 "…" 占位。
 * 选 30: 普通长回复(几千字)通常 10-25 块,30 足以覆盖;
 *        超长回复(万字级)截断后仍能看到最新内容,流式结束后恢复全量。
 */
private const val STREAMING_BLOCK_CAP = 30

// 流式渐进卡片的最小代码长度与档位口径统一由 [ProgressiveCard] 提供：
// 低于它不渲染卡片（避免半句 HTML 闪一下又重绘），达到后按几何档位逐步呈现。

/**
 * Phase 8.3: 支持链接点击的行内格式化 Text。
 *
 * - 渲染 [parseInline] 产出的 AnnotatedString(含 URL tag 注解)
 * - 点击链接区域 → 弹出二次确认对话框 → 用户确认后 Intent.ACTION_VIEW 打开外链
 * - 普通区域点击无响应(不干扰列表/卡片选中)
 *
 * v1.97: URL 点击增加二级确认(MuseDialog),避免误触打开外部链接。
 *        对话框提供"打开"和"复制链接"两个操作。
 */
@Composable
private fun LinkableText(
    annotatedText: AnnotatedString,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    /** v1.0.72: 长按非链接区域回调(气泡长按菜单用)。 */
    onLongPressOutside: (() -> Unit)? = null,
) {
    if (!hasUrlAnnotations(annotatedText)) {
        Text(
            text = annotatedText,
            style = style,
            color = color,
            modifier = modifier,
        )
        return
    }
    val context = LocalContext.current
    val nativeSource by rememberUpdatedState(LocalNativeChatLinkSource.current)
    val nativeOpener by rememberUpdatedState(LocalNativeChatLinkOpener.current)

    fun openNativeUrl(url: String): Boolean {
        if (!NativeChatDestination.isNativeUrl(url)) return false
        val destination = NativeChatDestination.parse(url)
        val source = nativeSource
        val opener = nativeOpener
        if (destination != null && source != null && opener != null) {
            opener(source, destination)
        } else {
            MuseToast.show(context.getString(R.string.chat_native_link_unavailable))
        }
        return true
    }

    val nativeLinks = remember(annotatedText) {
        annotatedText.getStringAnnotations("URL", 0, annotatedText.length)
            .filter { NativeChatDestination.parse(it.item) != null }
            .distinctBy { it.item }
    }
    val accessibleModifier = if (nativeLinks.isNotEmpty() && nativeSource != null && nativeOpener != null) {
        modifier.semantics {
            customActions = nativeLinks.map { link ->
                CustomAccessibilityAction(annotatedText.subSequence(link.start, link.end).text) {
                    openNativeUrl(link.item)
                }
            }
        }
    } else {
        modifier
    }
    var layoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }
    // v1.97: 待确认的 URL(null 表示无待确认链接)
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    // v1.97: 本会话是否已选择"不再确认"(长按或勾选后置 true,本会话内点击直接打开)
    var skipConfirm by remember { mutableStateOf(false) }

    // v1.97: 打开 URL 的公共逻辑(确认后或跳过确认时调用)
    val openUrl: (String) -> Unit = { url ->
        resultOf {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onError { msg, _ ->
            MuseToast.show(context.getString(R.string.markdown_open_link_failed, msg))
        }
    }

    Text(
        text = annotatedText,
        style = style,
        color = color,
        onTextLayout = { layoutResult = it },
        modifier = accessibleModifier.pointerInput(annotatedText) {
            detectTapGestures(
                // v1.97: 长按直接打开(跳过确认,同时自动开启"本会话不再确认")
                onLongPress = { offset ->
                    val layout = layoutResult ?: return@detectTapGestures
                    val pos = layout.getOffsetForPosition(offset)
                    val url = annotatedText.getStringAnnotations("URL", pos, pos)
                        .firstOrNull()?.item
                    if (url == null) {
                        // v1.0.72: 长按非链接区域 → 透传给气泡长按菜单
                        onLongPressOutside?.invoke()
                        return@detectTapGestures
                    }
                    if (NativeChatDestination.isNativeUrl(url)) return@detectTapGestures
                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                        MuseToast.show(context.getString(R.string.markdown_only_http))
                        return@detectTapGestures
                    }
                    skipConfirm = true
                    openUrl(url)
                },
                // v1.97: 单击 — 若已选"不再确认"则直接打开,否则弹确认对话框
                onTap = { offset ->
                    val layout = layoutResult ?: return@detectTapGestures
                    val pos = layout.getOffsetForPosition(offset)
                    val url = annotatedText.getStringAnnotations("URL", pos, pos)
                        .firstOrNull()?.item ?: return@detectTapGestures
                    if (openNativeUrl(url)) return@detectTapGestures
                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                        MuseToast.show(context.getString(R.string.markdown_only_http))
                        return@detectTapGestures
                    }
                    if (skipConfirm) {
                        openUrl(url)
                    } else {
                        pendingUrl = url
                    }
                },
            )
        },
    )

    // v1.97: URL 点击二级确认对话框(含"本会话不再确认"选项)
    pendingUrl?.let { url ->
        io.zer0.muse.ui.common.feedback.MuseDialog(
            onDismissRequest = { pendingUrl = null },
            title = context.getString(R.string.markdown_open_link_confirm_title),
            content = {
                Column {
                    Text(context.getString(R.string.markdown_open_link_confirm_message))
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = url,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        androidx.compose.material3.Checkbox(
                            checked = skipConfirm,
                            onCheckedChange = { skipConfirm = it },
                        )
                        Text(
                            text = context.getString(R.string.markdown_open_link_dont_ask_again),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmText = context.getString(R.string.markdown_open_link_confirm_open),
            onConfirm = {
                pendingUrl = null
                openUrl(url)
            },
            dismissText = context.getString(R.string.markdown_open_link_confirm_copy),
            onDismiss = {
                // v1.97: "复制链接"按钮 — 复制 URL 到剪贴板
                pendingUrl = null
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("url", url))
                MuseToast.show(context.getString(R.string.markdown_link_copied))
            },
        )
    }
}

/**
 * 代码块视图: 等宽字体 + 暖纸深色背景 + 横向滚动 + 行号 + 复制 + 折叠。
 *
 * Phase 8.3 增强:
 *  - 行号: 左侧 gutter 等宽对齐(右对齐数字)
 *  - 复制按钮: 右上角 ContentCopy 图标,Toast "已复制 N 行代码"
 *  - 自动折叠: 超过 30 行的代码块默认折叠(显示前 10 行),底部"展开 N 行"按钮
 */
@Composable
private fun CodeBlockView(block: MarkdownBlock.CodeBlock) {
    val context = LocalContext.current
    // 用统一的换行分割：\r\n 的每行末尾若残留 \r，行数与折叠判断都会偏。
    val codeLines = remember(block.code) { block.code.split(MARKDOWN_LINE_SPLIT) }
    val lineCount = codeLines.size
    val autoCollapseThreshold = 30
    val previewLineCount = 10
    // 默认折叠状态: 超过阈值则默认折叠;rememberSaveable 保证滚动/重组后状态保留
    var expanded by rememberSaveable(block.code) {
        mutableStateOf(lineCount <= autoCollapseThreshold)
    }
    val displayedLines = if (expanded) codeLines else codeLines.take(previewLineCount)
    val hiddenCount = lineCount - previewLineCount

    // v2.x: 代码块上下留白交给 markdownBlockGap,块内不再自带 Spacer;
    // 圆角升到 MuseShapes.medium(12dp,设计稿"代码块"档),内边距走阅读节奏令牌。
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MuseShapes.medium,
        tonalElevation = MuseElevation.low,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(MuseMarkdownRhythm.blockInner)) {
            // 顶部行: language 标签 + 复制按钮 + 行数
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    block.language?.takeIf { it.isNotBlank() }?.let { lang ->
                        Text(
                            text = lang,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    }
                    Text(
                        text = stringResource(R.string.markdown_line_count, lineCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
                MuseTactileButton(
                    icon = MuseIcons.copy,
                    onClick = {
                        // L6 已知限制: 复制代码未标注敏感(如含密钥的代码块),统一以纯文本写入剪贴板;
                        // 后续可结合内容检测判断是否敏感,暂不实现(工作量较大)。
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("code", block.code))
                        MuseToast.show(context.getString(R.string.markdown_copied_lines, lineCount))
                    },
                    contentDescription = stringResource(R.string.markdown_copy_code_cd),
                    tint = MaterialTheme.colorScheme.outline,
                    iconSize = 16.dp,
                )
            }
            Spacer(Modifier.height(MusePaddings.labelVerticalGap))
            // 代码内容: 行号 + 代码
            // Phase 10.5: 行号右对齐 + 固定宽度(按总行数位数计算),1/10/100 对齐美观
            // L-MD15 修复: gutter 宽度用文件级常量计算(原先 10/16 硬编码)
            val gutterWidth = (lineCount.toString().length * GUTTER_CHAR_WIDTH_DP).coerceAtLeast(GUTTER_MIN_WIDTH_DP).dp
            val codeTextColor = MaterialTheme.colorScheme.onSurfaceVariant
            val gutterText = remember(displayedLines.size) {
                (1..displayedLines.size).joinToString("\n")
            }
            val joinedCode = remember(displayedLines, expanded, hiddenCount) {
                buildString {
                    displayedLines.forEachIndexed { idx, line ->
                        if (idx > 0) append('\n')
                        if (!expanded && idx == previewLineCount - 1 && hiddenCount > 0) {
                            append(line)
                            append("  // …")
                        } else {
                            append(line)
                        }
                    }
                }
            }
            val highlightedCode = CodeHighlighter.highlight(joinedCode, block.language)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
            ) {
                Text(
                    text = gutterText,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = MuseMonoFontFamily,
                        textAlign = TextAlign.End,
                    ),
                    color = MaterialTheme.colorScheme.outline,
                    softWrap = false,
                    modifier = Modifier.width(gutterWidth).padding(end = 8.dp),
                )
                Box {
                    Text(
                        text = highlightedCode,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = MuseMonoFontFamily,
                        ),
                        color = codeTextColor,
                        softWrap = false,
                    )
                    // 折叠时在底部叠加从透明到背景色的渐变,营造"未完待续"的视觉提示
                    if (!expanded && hiddenCount > 0) {
                        val bgColor = MaterialTheme.colorScheme.surfaceVariant
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.verticalGradient(
                                        0.5f to Color.Transparent,
                                        1.0f to bgColor,
                                    ),
                                ),
                        )
                    }
                }
            }
            // 折叠/展开按钮(仅当超过阈值时显示)
            if (lineCount > autoCollapseThreshold) {
                Spacer(Modifier.height(4.dp))
                Surface(
                    color = Color.Transparent,
                    shape = MuseShapes.extraSmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        // H-MD6 修复: clickable 加 role=Role.Button 无障碍语义;
                        // heightIn(min=48.dp) 保证触摸目标≥48dp(原先 vertical=6.dp 仅约 28dp)
                        .heightIn(min = 48.dp)
                        .clickable(
                            role = Role.Button,
                            onClick = { expanded = !expanded },
                        )
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (expanded) MuseIcons.chevronUp else MuseIcons.chevronDown,
                            contentDescription = if (expanded) {
                                stringResource(
                                    R.string.common_collapse,
                                )
                            } else {
                                stringResource(R.string.common_expand)
                            },
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.size(4.dp))
                        Text(
                            text = if (expanded) {
                                stringResource(
                                    R.string.common_collapse,
                                )
                            } else {
                                stringResource(R.string.markdown_collapse_remaining, hiddenCount)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

/** 列表项视图: 缩进 + 符号(• 或 1.)。 */
@Composable
private fun ListItemView(
    block: MarkdownBlock.ListItem,
    baseStyle: TextStyle,
    baseColor: Color,
    linkColor: Color,
    codeBgColor: Color,
    citationUrls: List<String> = emptyList(),
    citationColor: Color = linkColor,
) {
    val marker = if (block.ordered) "${block.index}." else "•"
    // Phase 8.5 修复: parseInline 用 remember 缓存,与 Paragraph/Heading 路径保持一致
    val annotated = remember(block.text, baseColor, linkColor, codeBgColor, citationUrls, citationColor) {
        parseInline(block.text, baseColor, linkColor, codeBgColor, citationUrls, citationColor)
    }
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            text = marker,
            style = baseStyle,
            color = baseColor,
            modifier = Modifier.width(24.dp),
        )
        LinkableText(
            annotatedText = annotated,
            style = baseStyle,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 引用块视图: 左侧色条 + 浅背景。 */
@Composable
private fun QuoteView(
    block: MarkdownBlock.Quote,
    baseStyle: TextStyle,
    baseColor: Color,
    linkColor: Color,
    codeBgColor: Color,
    quoteTextColor: Color,
    citationUrls: List<String> = emptyList(),
    citationColor: Color = linkColor,
) {
    // Phase 8.5 修复: parseInline 用 remember 缓存,与 Paragraph/Heading 路径保持一致
    val annotated = remember(block.text, baseColor, linkColor, codeBgColor, citationUrls, citationColor) {
        parseInline(block.text, baseColor, linkColor, codeBgColor, citationUrls, citationColor)
    }
    // v2.x 长文排版:
    //  - 语义色改为中性 outline —— primary 是"挣来的"交互色,引用只是旁证,不该抢品牌绿;
    //  - 色条高度改为跟随整段文字(原固定 20dp,多行引用只有首行有竖条);
    //  - 上下留白交给 markdownBlockGap,内部仅保留色条与文字的紧凑间距。
    val accentColor = MaterialTheme.colorScheme.outline
    val barWidthDp = 3.dp
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                val barWidthPx = barWidthDp.toPx()
                val radiusPx = barWidthPx / 2f
                drawRoundRect(
                    color = accentColor,
                    topLeft = Offset.Zero,
                    size = Size(barWidthPx, size.height),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                )
            }
            .padding(start = barWidthDp + MusePaddings.contentGap),
    ) {
        LinkableText(
            annotatedText = annotated,
            style = baseStyle.copy(fontStyle = FontStyle.Italic),
            color = quoteTextColor,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * 行内格式解析: 粗体 **...** / 斜体 *...* / 行内代码 `...` / 链接 [...](...) /
 * 引用编号 [N](Phase 8.4 UrlCitation)。
 *
 * 颜色由调用方传入(buildAnnotatedString 内部非 @Composable,无法读 MaterialTheme)。
 * 解析顺序: 链接 [text](url) > 引用编号 [N] > 行内代码 > 粗体 > 斜体(正则 alternation 一次扫描)。
 * 嵌套语法(如 **`code`**)未完全支持,常见用法覆盖即可。
 *
 * Phase 8.4 UrlCitation: 当 [citationUrls] 非空时,文本中的 [N](N 为正整数)会被
 * 渲染为 secondary 色可点击注解,点击跳转到 citationUrls[N-1]。注意 [text](url)
 * 形式的标准 markdown 链接优先匹配,避免误把链接文本里的数字当引用。
 */
fun parseInline(
    text: String,
    baseColor: Color = Color.Unspecified,
    linkColor: Color = Color.Unspecified,
    codeBgColor: Color = Color.Unspecified,
    citationUrls: List<String> = emptyList(),
    citationColor: Color = linkColor,
): AnnotatedString {
    if (!hasInlineMarkdownSyntax(text, citationUrls.isNotEmpty())) {
        return AnnotatedString(CjkLatinSpacing.format(text))
    }
    return buildAnnotatedString {
        var lastEnd = 0
        var lastRealChar: Char? = null

        fun appendPlainSegment(raw: String) {
            if (raw.isEmpty()) return
            val spaced = CjkLatinSpacing.format(raw)
            if (CjkLatinSpacing.needsEdgeGap(lastRealChar, spaced.firstOrNull())) {
                append(CjkLatinSpacing.THIN_SPACE)
            }
            appendSegmentWithCitations(
                spaced,
                citationUrls,
                citationColor,
                CITATION_REGEX,
                baseColor,
                linkColor,
            )
            lastRealChar = spaced.lastOrNull() ?: lastRealChar
        }

        INLINE_REGEX.findAll(text).forEach { match ->
            if (match.range.first > lastEnd) {
                appendPlainSegment(text.substring(lastEnd, match.range.first))
            }
            when {
                // 链接 [text](url) — group 1=text, 2=url
                match.groupValues[1].isNotEmpty() -> {
                    val linkText = CjkLatinSpacing.format(match.groupValues[1])
                    val url = match.groupValues[2]
                    if (CjkLatinSpacing.needsEdgeGap(lastRealChar, linkText.firstOrNull())) {
                        append(CjkLatinSpacing.THIN_SPACE)
                    }
                    pushStringAnnotation(tag = "URL", annotation = url)
                    withStyle(
                        SpanStyle(
                            color = linkColor,
                            textDecoration = TextDecoration.Underline,
                        ),
                    ) {
                        append(linkText)
                    }
                    pop()
                    lastRealChar = linkText.lastOrNull() ?: lastRealChar
                }
                // 行内代码 `...` — group 3
                match.groupValues[3].isNotEmpty() -> {
                    val codeText = match.groupValues[3]
                    if (lastRealChar != null && !lastRealChar!!.isWhitespace() && CjkLatinSpacing.isCjk(lastRealChar!!)) {
                        append(CjkLatinSpacing.THIN_SPACE)
                    }
                    withStyle(
                        SpanStyle(
                            fontFamily = MuseMonoFontFamily,
                            background = codeBgColor,
                        ),
                    ) {
                        append('\u200A')
                        append(codeText)
                        append('\u200A')
                    }
                    val nextChar = text.getOrNull(match.range.last + 1)
                    if (nextChar != null && !nextChar.isWhitespace() && CjkLatinSpacing.isCjk(nextChar)) {
                        append(CjkLatinSpacing.THIN_SPACE)
                        lastRealChar = CjkLatinSpacing.THIN_SPACE
                    } else {
                        lastRealChar = codeText.lastOrNull() ?: lastRealChar
                    }
                }
                // 粗体 **...** — group 4
                match.groupValues[4].isNotEmpty() -> {
                    val boldText = CjkLatinSpacing.format(match.groupValues[4])
                    if (CjkLatinSpacing.needsEdgeGap(lastRealChar, boldText.firstOrNull())) {
                        append(CjkLatinSpacing.THIN_SPACE)
                    }
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(boldText)
                    }
                    lastRealChar = boldText.lastOrNull() ?: lastRealChar
                }
                // 斜体 *...* — group 5
                match.groupValues[5].isNotEmpty() -> {
                    val italicText = CjkLatinSpacing.format(match.groupValues[5])
                    if (CjkLatinSpacing.needsEdgeGap(lastRealChar, italicText.firstOrNull())) {
                        append(CjkLatinSpacing.THIN_SPACE)
                    }
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(italicText)
                    }
                    lastRealChar = italicText.lastOrNull() ?: lastRealChar
                }
            }
            lastEnd = match.range.last + 1
        }
        if (lastEnd < text.length) {
            appendPlainSegment(text.substring(lastEnd))
        }
    }
}

/**
 * Phase 8.4: 把一段普通文本中的 [N] 引用编号渲染为可点击 URL 注解。
 * 仅当 N 在 citationUrls 范围内时才注解,其他 [N] 当普通文本输出。
 *
 * v1.97: 增加纯文本 URL 自动识别(linkify 式自动链接)。
 * 普通文本中的 http/https URL 会被自动渲染为 primary 色可点击链接。
 * URL 优先于 [N] 引用扫描,避免 URL 内的 [数字] 被误匹配。
 *
 * Phase 8.5 清理: 移除未使用的 mainRanges / segmentOffset 参数(原设计用于防止
 * [N] 引用扫描误入 [text](url) 内部,但 citationRegex 只匹配纯数字 [N],
 * 与 [text](url) 的 [非空文本](...) 结构天然不重叠,无需此保护)。
 */
private fun AnnotatedString.Builder.appendSegmentWithCitations(
    segment: String,
    citationUrls: List<String>,
    citationColor: Color,
    citationRegex: Regex,
    baseColor: Color,
    linkColor: Color = citationColor,
) {
    if (segment.isEmpty()) {
        append(segment)
        return
    }
    // v1.97: 先扫描纯文本 URL,把文本切成 URL 段和普通段
    var urlLast = 0
    URL_AUTOLINK_REGEX.findAll(segment).forEach { urlMatch ->
        // URL 之前的普通文本走 [N] 引用扫描
        if (urlMatch.range.first > urlLast) {
            appendCitationOnly(
                segment.substring(urlLast, urlMatch.range.first),
                citationUrls,
                citationColor,
                citationRegex,
            )
        }
        // URL 本身渲染为 primary 色可点击链接
        val url = urlMatch.value
        pushStringAnnotation(tag = "URL", annotation = url)
        withStyle(
            SpanStyle(
                color = linkColor,
                textDecoration = TextDecoration.Underline,
            ),
        ) {
            append(url)
        }
        pop()
        urlLast = urlMatch.range.last + 1
    }
    // URL 之后的剩余文本走 [N] 引用扫描
    if (urlLast < segment.length) {
        appendCitationOnly(
            segment.substring(urlLast),
            citationUrls,
            citationColor,
            citationRegex,
        )
    }
}

/**
 * v1.97: 把一段纯文本中的 [N] 引用编号渲染为可点击 URL 注解(不含 URL 自动识别)。
 * 从 appendSegmentWithCitations 抽出,供 URL 分段后的普通文本复用。
 */
private fun AnnotatedString.Builder.appendCitationOnly(
    text: String,
    citationUrls: List<String>,
    citationColor: Color,
    citationRegex: Regex,
) {
    if (citationUrls.isEmpty() || text.isEmpty()) {
        append(text)
        return
    }
    var segLast = 0
    citationRegex.findAll(text).forEach { cm ->
        if (cm.range.first > segLast) {
            append(text.substring(segLast, cm.range.first))
        }
        val n = cm.groupValues[1].toIntOrNull() ?: 0
        val url = citationUrls.getOrNull(n - 1)
        if (url != null) {
            pushStringAnnotation(tag = "URL", annotation = url)
            withStyle(
                SpanStyle(
                    color = citationColor,
                    fontWeight = FontWeight.Bold,
                ),
            ) {
                append(cm.value)
            }
            pop()
        } else {
            append(cm.value)
        }
        segLast = cm.range.last + 1
    }
    if (segLast < text.length) {
        append(text.substring(segLast))
    }
}

/**
 * Markdown 表格渲染：宽表（>= 4 列）自动横向滚动，单元格支持行内格式解析。
 */
@Composable
private fun TableView(
    table: MarkdownBlock.Table,
    baseColor: Color,
    linkColor: Color,
    codeBgColor: Color,
    citationUrls: List<String>,
    citationColor: Color,
) {
    val headerColor = MaterialTheme.colorScheme.onSurface
    val rowLineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.13f)
    val headerBg = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
    val columnCount = maxOf(table.headers.size, table.rows.maxOfOrNull { it.size } ?: 0, 1)
    val wideTable = columnCount >= 4
    val colMinWidth = MusePaddings.maxInlineWidth

    val tableModifier = if (wideTable) {
        Modifier.horizontalScroll(rememberScrollState())
    } else {
        Modifier.fillMaxWidth()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MuseShapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = tableModifier) {
            Row(modifier = if (wideTable) Modifier else Modifier.fillMaxWidth()) {
                for (colIndex in 0 until columnCount) {
                    val header = table.headers.getOrElse(colIndex) { "" }
                    val annotated = remember(header, headerColor, linkColor, codeBgColor, citationUrls, citationColor) {
                        parseInline(header, headerColor, linkColor, codeBgColor, citationUrls, citationColor)
                    }
                    Text(
                        text = annotated,
                        style = MaterialTheme.typography.labelMedium,
                        color = headerColor,
                        modifier = (if (wideTable) Modifier.width(colMinWidth) else Modifier.weight(1f))
                            .background(headerBg)
                            .padding(MuseMarkdownRhythm.tableCellHeader),
                        textAlign = TextAlign.Start,
                    )
                }
            }
            HorizontalDivider(color = rowLineColor, thickness = MusePaddings.dividerThickness)
            table.rows.forEachIndexed { rowIndex, row ->
                Row(modifier = if (wideTable) Modifier else Modifier.fillMaxWidth()) {
                    for (colIndex in 0 until columnCount) {
                        val cell = row.getOrElse(colIndex) { "" }
                        val annotated = remember(cell, baseColor, linkColor, codeBgColor, citationUrls, citationColor) {
                            parseInline(cell, baseColor, linkColor, codeBgColor, citationUrls, citationColor)
                        }
                        Text(
                            text = annotated,
                            style = MaterialTheme.typography.bodySmall,
                            color = baseColor,
                            modifier = (if (wideTable) Modifier.width(colMinWidth) else Modifier.weight(1f))
                                .padding(MuseMarkdownRhythm.tableCellBody),
                            textAlign = TextAlign.Start,
                        )
                    }
                }
                if (rowIndex < table.rows.lastIndex) {
                    HorizontalDivider(color = rowLineColor.copy(alpha = 0.5f), thickness = MusePaddings.dividerThickness)
                }
            }
        }
    }
}

/**
 * v1.0.53: 解析 cover 字段为本地文件。
 *
 * 规则:
 *  - "covers/xxx.jpg" → filesDir/covers/xxx.jpg
 *  - "file:///path/xxx.jpg" → 直接解析路径
 *  - 其他 → filesDir/xxx
 *  - 注入 [resolver] 时优先使用(测试/自定义存储)
 */
@Composable
private fun resolveCoverFile(cover: String, resolver: ((String) -> File?)?): File? {
    if (resolver != null) return resolver(cover)
    val context = LocalContext.current
    return when {
        cover.startsWith("covers/") -> File(File(context.filesDir, "covers"), cover.removePrefix("covers/"))
        cover.startsWith("file://") -> File(cover.removePrefix("file://"))
        else -> File(context.filesDir, cover)
    }
}
