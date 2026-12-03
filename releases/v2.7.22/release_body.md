# Muse v2.7.22

这次更新让 Agent 的旧对话更容易找回，长任务可以继续追问和接管。插件与 MCP 有了更清楚的选装入口，视频生成中断后也能按原任务续查。

## Agent 与对话

- **Agent 对话历史**：经典首页和抽屉首页都能打开当前助手的历史。修复部分旧版升级后 Agent 聊天列表不显示的问题，保留原对话与任务会话各自的归属。
- **回复模型名**：「Agent 设置 → 显示」新增「显示回复模型名」，默认关闭。打开后显示每条回复实际使用的模型，缺少记录的旧消息不显示。
- **协作团队与私信**：「Agent 工作台 → 助手」可直接配置协作团队，也能查看助手之间的委派回信。
- **发言指南**：移到「通用与外观 → 聊天」，默认开启，保留已经关闭的设置。简单问题直接答，复杂任务先交代结果，再补必要细节。聊天、Agent 与后台生成共用这项偏好，任务指定的语言、语气、格式和原文仍按要求处理。
- **默认助手提示词**：中英文内置模板精简到助手身份与关系，新建助手使用精简版。已有默认助手只有提示词与旧内置版本完全一致时才更新，用户改过的提示词原样保留。
- **比较卡、清单与模板**：对话可展示原生方案比较卡和可勾选清单，Spaces 保留清单状态。回复可另存为可回看的版本清单。单聊和群聊的模板支持填变量、预览和追加，替换现有草稿前会询问。
- **偏好和空间技能**：可以给本轮回复附上一条临时偏好，或从对话长按将明确的偏好和技能保存到指定助手与空间。可回看来源，在同一空间的后续对话里选用技能。

## 任务、跟进与通知

- **找到某一次任务**：Agent 可以追问当前会话内任务的具体运行轮次。任务详情保留计划、步骤、审批、结果审核和已上报的模型用量，可按状态、来源或时间查找。
- **补充指令与审核**：尚未被领取的任务指令可以改写或撤回。后台任务结果回到来源会话，主助手可以结合上下文转述。需要用户决定时，通知和卡片会打开对应任务。
- **中断恢复与逐步自动化**：可将惯例设为逐步执行，启动时固定本轮计划。暂停、跳过、补录和确认重试可以从运行详情处理，结果不明的设备操作会先等核对。确认过的步骤可以接着用，避免再次执行。
- **定时任务**：支持每日多个执行时刻、跨午夜条件与电量变化条件。速记、通知及工具动作可编辑，执行历史能查看原轮次及实际的完成、跳过或失败状态。
- **公开 GitHub PR 跟进**：在 Agent 里明确提出跟进某个公开 PR，确认后建立基线，状态、最新提交或变更数量变化时回到原对话。修复系统通知失败后无法重试、重复写会话，以及关闭后台调度期间仍发送积压的问题。重新开启后会按规则补发。
- **任务提醒与 Tasker**：通知投递重试与任务执行分开，避免重复运行或重复写入。修复多条过期提醒补发时丢项，以及并发 Tasker 广播偶发重复触发。

## 手机自动化

- **本机无线调试**：「UI 自动化 → 本机无线调试」可在 Android 11 及以上完成本机配对、发现连接端口并自检。发现不到端口时可手动填写，连接和使用仍需本人确认及相应工具授权。
- **视觉识屏模型**：默认跟随 Agent 主模型，未单独设置 Agent 主模型时使用应用当前主模型。也可以为视觉操控单独选择模型。模型缺配置或不支持图片时显示「需配置」。
- **后台屏接管**：从任务卡或工作台查看虚拟屏并手动接管。画面中断时暂停输入，交还控制后重新观察屏幕再继续。同一应用冲突、任务取消和失败时有明确的处理状态。
- **问当前屏与系统分享**：系统助理、快速记录浮层和「Muse 问图」可在支持的设备上把当前屏幕、截图或照片带入对话。先预览并编辑说明，经确认后加入草稿。系统保护界面继续由本人操作。
- **示范保存为技能**：录制结束后可编辑步骤，核对应用版本、控件和人工确认项，再保存为技能或惯例。可用录制快照试跑检查，不会为了检查而点击应用。
- **设备操作和权限反馈**：改进通讯录、日历、相册、剪贴板、音量、亮度和应用管理的权限及结果反馈。识屏会区分控件、视觉与 OCR，遇到系统授权页面会交还本人。系统快捷设置可添加「Muse 自动化」磁贴。

## 插件与 MCP

- **插件管理与市场**：启用、停用、卸载和安装会显示真实结果。安装中途失败会尝试恢复旧插件与工具。市场增加搜索、未安装筛选和投稿入口，投稿进入 GitHub 审核。
- **在对话里审批安装**：助手可查找插件并提交安装卡，用户先核对插件、版本和所需权限，再决定是否安装。
- **更多可导入包**：插件管理可预览并导入 Muse 插件、纯技能 ZIP，以及符合支持范围的 Operit `.toolpkg`。依赖 Operit 专属宿主或组件的包会给出具体原因。卸载技能时会清理对应包文件。
- **MCP 市场**：可浏览精选服务与 Registry 目录，按认证、传输、访问范围和运行环境筛选。预览所需配置后选择安装，再启用、发现工具和绑定助手。登录与撤销凭据的状态更加明确，修复打开市场时在 Android 上崩溃的问题。

## 连接、渠道与轻量云电脑

- **连接服务**：移除独立 Web 客户端及浏览器聊天入口，Android 设置保留「连接服务」，继续承载渠道回调和 A2A。更新内置手册，移除公开分支上的开发过程文档。
- **A2A 连接管理**：兼容 A2A 1.0 JSON-RPC 文本任务，可按连接查询、取消或撤销。支持的手机任务与产物共享走单独授权，手机上逐条核对与确认。
- **飞书、微信与渠道会话**：改进账号换绑、连续消息合并、回复去重和失败复核。可回看与另存原会话附件，支持的 Office 文档和带文字层 PDF 可提取摘录。获批的工作流请求可按原会话查看进度和取回允许的结果。
- **轻量云电脑和私密浏览器**：专用节点可由本人登录 HTTPS 网站，按站点保存、恢复或清除加密登录状态。所存登录仅在本人恢复时使用。改进云端脚本取消、受限目录权限变更和浏览器控制状态处理。

## 语音、创作与产物

- **语音克隆用于播报**：克隆页补了 API Key、服务权限及样本上传引导。「语音播报 → 选择克隆音色」可试听并选用 ElevenLabs 或 Fish Audio 的音色。克隆和合成使用对应服务商的账户、权限与额度。
- **语音输入和对话**：改进按住说话、松手后的收尾和迟到结果回填。语音对话与任务语音插话会先保留可编辑转写，本轮发送仍由用户确认。识别中断时保留已经收到的文字。
- **视频任务续查**：聊天或创作工坊提交的视频任务可沿原远端编号继续查询。在已有结果时可以单独重新下载，缺参考图时按提示补回。提交状态未知时会先提示核对，避免重复提交和计费。
- **文件产物与预览**：支持生成 PDF、DOCX、XLSX 和 SVG 图表。聊天和工作区可预览常见文档、音频、图片及视频，文件可另存。文件移动后更新产物引用，外部移动也可从原卡片重新定位。
- **创作配置与服务检查**：语音、图片、视频设置与实际调用共用供应商和模型选择。可试听云端播报，设置变更后会清除旧的测试结果。无效或停用配置会显示原因。

## 备份、记忆与工作区

- **恢复备份前先看内容**：本机自动快照、便携备份与云端备份可预览将恢复的数据。兼容的便携备份可选合并或覆盖。修复数据库恢复失败后仍继续写入、设置部分恢复和恢复期间旧任务写回的问题。数据库升级至 143。
- **记忆图谱与来源**：修复快速切换助手或记忆空间时旧图谱覆盖新图谱的问题。用户明确保存的偏好可保留原会话出处，记忆和技能继续按助手及空间隔离。
- **每个会话的目录授权**：可选择对话能访问的工作区目录，移除或撤权后不再交付该授权下未发出的结果。备份包含会话目录规则，缺少规则的旧归档恢复后需重新确认目录范围。
- **分享、搬移和另存文件**：分享多文件可进入独立草稿，切换会话或重开后按原会话恢复。改进本机和系统授权目录的复制、移动和写入，失败时保留原件并处理未完成的暂存。修复移除挂载后重启时目录又出现的问题。

## 模型、设置与工程维护

- **免费模型与供应商检查**：免费入口统一为「免费模型」，默认配置更新至 Agnes 3.0 Flash，模型目录补齐对应能力与上下文预算。服务刷新失败保留上次可用配置。供应商检查可区分认证、额度、限流、模型、地址和网络问题。
- **首启与诊断**：完成过的首启步骤可在重开后接着走，未通过检查的连接不会成为默认。诊断和崩溃分享使用脱敏摘要，后台运行异常可从相应设置查看。
- **运行环境和发行校验**：CI 对齐 Android SDK 36 和按需运行环境，检查 proot 库与运行环境清单。正式候选记录源码、版本、架构和签名，并在发布前核对安装包摘要。更新相关回归、设置文案与多语言资源。

---

# Muse v2.7.22 (English)

This update makes older Agent conversations easier to find, adds clearer ways to follow up on or take over long tasks, improves plugin and MCP setup, and lets you resume video jobs without submitting them again.

## Agent and conversations

- **Agent chat history**: Both home layouts can open the current assistant's history. Fixed cases where an upgrade hid older Agent conversations. Chat and task conversations retain their original ownership.
- **Reply model names**: Agent Settings → Display adds a switch, off by default. It shows the recorded model for each reply and leaves older replies without a model record unlabeled.
- **Teams and direct messages**: Open team settings and read delegation replies from the Assistants tab in the Agent workbench.
- **Response style guide**: Now under General & Appearance → Chat, on by default. Existing opt-outs are respected. Chat, Agent, and background requests share a preference for direct answers, results first, and useful detail while respecting required languages, tones, formats, and source text.
- **Default assistant prompt**: The built-in Chinese and English prompts retain the assistant's identity and relationship. New assistants use the shorter template. An existing default prompt is updated only if it exactly matches an older built-in template.
- **Comparison cards, checklists, and templates**: Chats can display native comparisons and checklists whose state persists in Spaces. Save replies as versioned checklists, or fill in and preview templates in one-to-one and group chats before appending or replacing a draft.
- **Preferences and space skills**: Attach a preference to one reply or save an explicit preference or skill to a chosen assistant and space. Review its source and reuse skills in that space.

## Tasks, follow-ups, and notifications

- **Find a specific task run**: Ask about a particular run in the current conversation. Task details retain plans, steps, approvals, reviewed results, and reported model usage. Search by status, source, or time.
- **Update instructions and review results**: Edit or withdraw instructions before a task takes them. Background results return to the source conversation. Cards and notifications open the relevant task when a decision is needed.
- **Resume and run step by step**: Each staged automation run keeps its plan. Pause, supply missing results, skip, or confirm a retry from the run details. Uncertain device actions wait for review, and completed steps can be reused without replaying them.
- **Scheduled tasks**: Schedule several times per day, use conditions that cross midnight, or trigger on a battery-level change. Edit note, notification, and tool actions, and see the outcome of each run.
- **Watch public GitHub pull requests**: Confirm a PR watch in Agent to establish a baseline. State, latest commit, or change-count updates return to the original conversation. Failed system notifications can retry without duplicating chat entries. Pending alerts wait while background scheduling is off.
- **Reminders and Tasker**: Notification retries are separate from task execution. Fixed lost entries when retrying multiple overdue reminders and occasional duplicates from concurrent Tasker broadcasts.

## Phone automation

- **On-device wireless debugging**: On Android 11 and later, pair, discover the local connection port, and check readiness under UI Automation → On-device Wireless Debugging. Enter the port manually if discovery fails. Connection and use require user confirmation and the corresponding permissions.
- **Vision model**: Device vision uses the main Agent model by default, falling back to the current app model when no Agent model is selected. A separate device vision model can still be selected. Missing configuration and unsupported image input are shown as setup issues.
- **Take over a virtual display**: Open a task's virtual display from its card or workbench, take control, and hand it back. Input pauses when the feed is interrupted, and the assistant observes the screen again after handoff. App conflicts, cancellations, and failures are reported.
- **Ask about the current screen**: On supported devices, bring screenshots or photos in through the system assistant, quick-capture overlay, or Muse image sharing. Preview and edit the draft first. Protected system screens stay under user control.
- **Save a demonstration as a skill**: Review and edit steps, check app versions and controls, then save a skill or routine. A snapshot-based check can flag missing or ambiguous controls without tapping the app.
- **Device permissions and feedback**: Improved results for contacts, calendars, photos, clipboard, volume, brightness, and app management. Screen reading distinguishes controls, vision, and OCR. Add a Muse Automation tile in Android Quick Settings.

## Plugins and MCP

- **Plugin management and marketplace**: Enable, disable, uninstall, and install actions report their actual result. Incomplete installs attempt to restore the previous plugin and tools. Search, filter for uninstalled plugins, or submit a listing for GitHub review.
- **Approve installs in chat**: The assistant can find a plugin and present its version and permissions in an install card for you to review.
- **More import formats**: Preview and import Muse plugins, skill-only ZIPs, and supported Operit `.toolpkg` packages. Packages that need Operit-specific host features or dependencies report the reason. Skill removal also cleans up its package files.
- **MCP marketplace**: Explore curated services and Registry entries. Filter by authentication, transport, access scope, and runtime. Review and install a connection before enabling it, discovering tools, and binding it to an assistant. Sign-in and revocation status is clearer. Fixed a crash when opening the marketplace on Android.

## Connections, channels, and cloud computers

- **Connection Service**: The Android settings entry continues to serve channel callbacks and A2A after removal of the standalone Web client and browser chat entry. Updated the built-in guides and cleaned up development-only documentation on the public branch.
- **A2A connection management**: Supports A2A 1.0 JSON-RPC text tasks and per-connection status, cancellation, and revocation. Supported phone tasks and artifact sharing require separate authorization and confirmation on the phone.
- **Feishu, WeChat, and channel conversations**: Improved account changes, message batching, reply deduplication, and review after uncertain delivery. View or save attachments from their source conversations and extract snippets from supported Office and text-layer PDF files. Approved workflow requests can report status and permitted results back to the source conversation.
- **Cloud computers and private browsing**: On a dedicated node, sign in to an HTTPS site yourself and save, restore, or clear the encrypted sign-in state for that site. It is restored only by user action. Improved remote cancellation, handling of workspace permission changes, and browser control status.

## Voice, media, and artifacts

- **Cloned voices for read aloud**: The cloning page explains API keys, service permissions, and recording uploads. Preview and select an ElevenLabs or Fish Audio voice from the Read Aloud settings. Cloning and synthesis use the selected provider's account, permissions, and quota.
- **Voice input and conversations**: Improved push-to-talk timing, final transcription, and draft recovery. Voice conversations and task interruptions keep editable transcripts for review before sending. Partial text survives recognition failures.
- **Resume video jobs**: Continue checking the original remote job from chat or Media Studio, or retry only the download. Restore missing reference images when prompted. When submission could not be confirmed, check the provider before retrying to avoid another charge.
- **Files and previews**: Generate PDF, DOCX, XLSX, and SVG charts. Preview supported documents, audio, images, and video from chat or the workspace. Save copies, keep artifact links current when files move, or locate a moved file from its original card.
- **Media configuration and checks**: Speech, image, and video settings use the same provider and model selection as requests. Preview cloud reading, and see why a configuration is invalid or disabled. Editing the configuration clears the previous check result.

## Backups, memory, and workspaces

- **Preview before restoring**: Inspect local snapshots, portable backups, and cloud backups before applying them. Compatible portable backups offer merge and replace choices. Improved handling of interrupted restores, partial settings, and stale writes during recovery. The database schema is now at version 143.
- **Memory graph and sources**: Fixed a race where an old graph could replace the current one after quickly switching assistants or spaces. Explicit preferences retain their conversation source, with memory and skills scoped to the relevant assistant and space.
- **Per-conversation folder access**: Choose which workspace folders a chat can access. Undelivered results are withheld when the corresponding access is revoked. Backups retain conversation folder rules. Older backups without those rules require folders to be authorized again.
- **Share, move, and save files**: Share multiple files into a draft that belongs to the source chat. Improved copies, moves, and writes in local and system-authorized folders, with cleanup of incomplete staging and preservation of originals on failure. Fixed removed mounts reappearing after restart.

## Models, settings, and maintenance

- **Free model and provider checks**: Simplified the Free Model label and updated the built-in default to Agnes 3.0 Flash. Updated the catalog's model capabilities and context budgets. Failed refreshes keep the last usable configuration. Provider checks distinguish sign-in, quota, rate limits, model, address, and network errors.
- **Onboarding and diagnostics**: Resume completed onboarding steps after reopening the app. A connection becomes the default after a successful check. Diagnostic and crash exports use redacted summaries, and background execution problems are easier to find in settings.
- **Runtime and release verification**: CI uses Android SDK 36 and checks the on-demand runtime manifests and proot libraries. Release candidates record their source, version, ABIs, and signature. Package hashes are verified before publication. Updated regression checks, settings copy, and translations.
