# ITPilot

基于多智能体协同的企业IT智能服务台。第一阶段交付本地工作台、工单处理流程和后续AI模块的项目骨架。

## 访问地址

| 服务 | 默认地址 |
| --- | --- |
| 全容器化工作台 | [http://127.0.0.1:18573/](http://127.0.0.1:18573/) |
| 全容器化就绪检查 | [http://127.0.0.1:18573/api/health/readiness](http://127.0.0.1:18573/api/health/readiness) |
| Docker基础设施版工作台 | [http://127.0.0.1:15173/](http://127.0.0.1:15173/) |
| Docker基础设施版就绪检查 | [http://127.0.0.1:15173/api/health/readiness](http://127.0.0.1:15173/api/health/readiness) |
| Windows原生版工作台 | [http://127.0.0.1:5173/](http://127.0.0.1:5173/) |
| Windows原生版后端存活检查 | [http://127.0.0.1:8080/api/health](http://127.0.0.1:8080/api/health) |
| Windows原生版就绪检查 | [http://127.0.0.1:8080/api/health/readiness](http://127.0.0.1:8080/api/health/readiness) |

## Spring AI智能聊天

Java 21和Spring Boot 4.2.0保持不变。使用[Spring AI 2.1.0](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/)的`spring-ai-client-chat`、`spring-ai-openai`和OpenAI Java SDK，通过`ChatClient`访问兼容Chat Completions的模型。新增Flyway及其PostgreSQL模块、前端`react-markdown`和`remark-gfm`。

### 模型配置与部署

在有Docker权限的PowerShell中，从项目目录重建应用。现有PostgreSQL和Redis继续运行。Flyway将现有初始化架构记为V1基线，再执行`V2__ai_chat.sql`。V2为会话消息增加生成状态和Token字段，并创建模型配置与工具操作表。

```powershell
docker compose up -d --build --no-deps --wait --wait-timeout 180 backend frontend
```

从[模型配置](http://127.0.0.1:18573/settings/model)保存参数后，可以测试实际模型连接。要在页面填写和保存API Key，先给后端容器配置`ITPILOT_AI_ENCRYPTION_KEY`。[智能服务台](http://127.0.0.1:18573/chat)提供会话、流式问答、Markdown、停止生成和工单操作确认。暂时没有模型凭据时，工单模块仍可使用。

| 环境变量 | 用途 |
| --- | --- |
| `ITPILOT_AI_BASE_URL` | 供应商的API根地址，通常以`/v1`结束。默认`https://api.openai.com/v1`。地址中不包含`/chat/completions`或凭据。 |
| `ITPILOT_AI_MODEL`、`ITPILOT_AI_API_KEY` | 供应商给出的模型名和API Key。可通过本机环境变量或受保护的部署配置提供。 |
| `ITPILOT_AI_TEMPERATURE`、`ITPILOT_AI_MAX_TOKENS` | 模型参数，默认`0.3`和`1024`。供应商须支持所设置的参数。 |
| `ITPILOT_AI_STREAM_USAGE` | 默认开启，向上游请求流式用量。若供应商拒绝该选项，可关闭。页面仅统计上游实际返回的Token用量。 |
| `ITPILOT_AI_ENCRYPTION_KEY` | 页面保存API Key时需要的32字节随机主密钥，以Base64提供。保存在部署端，与数据库备份分开，并在重建时复用。 |
| `ITPILOT_AI_ALLOWED_HOSTS` | 以逗号分隔的额外受信任HTTPS模型主机。部署时配置的Base URL所属服务已允许。 |
| `ITPILOT_AI_ALLOW_HTTP` | 默认关闭。仅用于部署方明确配置的可信HTTP端点，例如本机模型。 |

可以在执行Compose命令前直接给当前PowerShell设置环境变量。用以下方式输入供应商密钥，避免将密钥写进命令历史。

```powershell
$env:ITPILOT_AI_BASE_URL = Read-Host '模型API Base URL'
$env:ITPILOT_AI_MODEL = Read-Host '模型名称'
$secret = Read-Host '模型API Key' -AsSecureString
$env:ITPILOT_AI_API_KEY = [System.Net.NetworkCredential]::new('', $secret).Password
```

页面的API Key为空表示继续使用当前地址对应的密钥。更换供应商地址时应提供新密钥。页面保存的密钥使用AES-256-GCM加密后写入PostgreSQL，查询接口仅返回配置状态。模型页面和聊天当前沿用本地演示用户，跨用户权限隔离尚未实现。部署到服务器时先为访问入口配置认证和HTTPS，再授予用户访问权限。

### 模块与接口

| 模块 | 职责 |
| --- | --- |
| `model` | 模型配置、地址校验、密钥加密、客户端构建和连接测试 |
| `chat` | 会话API、SSE流式输出、模型请求和停止生成 |
| `agent` | 独立决策循环、任务状态、执行限制和持久化记录 |
| `memory` | PostgreSQL会话及消息、生成状态、Token用量、上下文窗口 |
| `tool` | Spring AI工具声明、参数校验、持久化执行记录及确认事务 |
| `prompt` | 从资源文件加载企业IT助手系统提示词，用户提示词来自当前消息和会话历史 |

| 方法与路径 | 用途 |
| --- | --- |
| `GET /api/ai/model`、`PUT /api/ai/model` | 查询安全配置视图、保存配置 |
| `POST /api/ai/model/test` | 用已保存的配置发出最小文本请求 |
| `GET /api/chat/conversations`、`POST /api/chat/conversations` | 列出及创建会话 |
| `GET /api/chat/conversations/{id}`、`DELETE /api/chat/conversations/{id}` | 查询会话、历史及工具记录，或删除会话 |
| `POST /api/chat/conversations/{id}/messages` | 提交`requestId`和`text`。SSE事件包括`start`、`delta`、`tool`、`agent`、`sources`、`error`及`done` |
| `POST /api/chat/conversations/{id}/turns/{requestId}/stop` | 停止当前生成或取消等待中的Agent任务，已接收的回复保存在会话里 |
| `POST /api/chat/conversations/{id}/tools/{approvalId}/decision` | 提交`{"approve":true}`确认或`{"approve":false}`取消 |

查询和列表工具直接调用`TicketService`。创建和修改工具先记录待确认操作，确认后才由`TicketService`执行。相同生成轮次中的相同工具参数合并到同一条操作记录，重复确认返回上次结果。工单写入和成功状态在同一事务提交。每轮上下文最多取最近24条、总计约24000字符的消息。在模型返回首个响应块前遇到网络错误、429或上游5xx，可重试一次。整轮生成最多110秒。

### 验收状态

| 检查 | 结果 |
| --- | --- |
| 应用构建 | Spring Boot可执行JAR和React生产构建通过，现有后端测试通过。 |
| OpenAI协议集成 | 通过本机OpenAI兼容测试端点，经Nginx验证普通问答、分段SSE、多轮上下文、Token返回、认证错误和503重试。停止生成后保留已收到的文本，并确认上游HTTP流已断开。 |
| 工单确认 | 测试端点发出四种工具调用。确认创建、取消不写入、并发重复确认只生成一张工单、确认后更新及原工单接口均完成隔离环境校验。 |
| 页面和持久化 | 浏览器验证模型连接测试、密钥不回显、Markdown及取消卡片。隔离的PostgreSQL和后端进程均重启后，会话、工具决策及工单仍可查询。移除环境API Key后，保存在数据库中的加密密钥仍能调用测试端点。 |
| Docker升级 | 2026-12-07，Docker构建阶段访问Maven Central时TLS握手失败，改用本机打好的JAR和React生产产物构建前后端镜像。两个新版容器均达到`Healthy`。18573加载新版前端，模型配置API返回HTTP 200。PostgreSQL、pgvector和Redis就绪，原有`IT-00001`和`IT-00002`仍可查询。 |
| Docker会话与SSE | 18573通过会话创建、列表、详情和删除验收。Nginx转发的SSE健康探针收到`ready`和`complete`事件。未配置模型时，问答和连接测试接口均返回配置提示。 |
| 真实供应商 | 使用`gpt-6.1-sol`通过Chat Completions连接测试，返回HTTP 200和实际文本。首次流式测试中途断开，关闭「请求流式Token用量」后复测收到43个SSE文本事件，最终状态为`COMPLETE`。真实模型执行`get_ticket`查询测试工单`IT-00001`，下一轮省略编号时能回答同一工单的编号。已从会话详情接口查到两轮消息和工具执行记录。取消创建「VPN连通性验收」后，工具记录为`CANCELLED`，工单列表没有新增同名工单。第二次由用户确认创建后，`create_ticket`为`EXECUTED`，工单列表仅新增`IT-00005`。用户确认修改后，`update_ticket`为`EXECUTED`，工单从「待处理」转为「处理中」，状态变更已写入记录。 |
| 后端重启持久化 | 仅重启后端容器后，18573就绪检查通过，PostgreSQL、pgvector和Redis正常。`IT-00001`至`IT-00005`均可查询，`IT-00005`保留「处理中」及状态变更记录。验收会话保留8条消息和3条工具记录，已保存的模型配置与密钥状态也保留。 |

这一阶段继续使用现有PostgreSQL卷。MCP、多Agent和跨用户权限隔离仍属于后续阶段。

## 独立Agent执行引擎

通用IT问答与工单在现有SSE接口上使用独立Agent执行引擎。重构前，`ChatGeneration.talk()`直接遍历模型返回的工具调用，工具提出审批后原执行循环仍可完成回复。重构后，`ChatGeneration`管理会话、模型流和停止信号，`AgentExecutor`决定是否执行下一轮，等待补充信息或审批时暂停任务。知识库问答继续使用原有检索及引用链路。

参考[Ragent的Agent模块与模型、RAG分层](https://github.com/nageoffer/ragent#-ragent-核心设计)，在ITPilot中沿用现有Spring AI客户端与工单事务。每次模型请求通过[Spring AI的自定义工具执行设置](https://docs.spring.io/spring-ai/reference/api/tools.html)关闭内置工具循环。

| 核心类 | 职责 |
| --- | --- |
| `AgentExecutor` | 接收执行上下文，按模型所选工具执行，将真实结果作为下一轮的观察值。模型给出最终回答，或需要补充信息与审批时，返回任务结果。 |
| `ToolRegistry`、`ToolExecutor` | 登记允许的工具、参数字段和风险类型。执行工具、限制耗时、处理异常，记录实际结果。工单业务仍由`TicketTools`和`TicketService`完成。 |
| `ExecutionGuard` | 使用规范化工具参数检测重复调用，控制模型决策轮次、调用次数、任务时限和单次工具时限。 |
| `AgentStore` | 管理任务启动、暂停、恢复和历史。Flyway V4创建`ai_agent_run`及`ai_agent_event`，工具步骤关联已有的`ai_tool_call`参数和结果。 |
| `ChatGeneration` | 接收SSE请求，连接模型及执行器，提供取消控制并保存最终回复和Token用量。 |

**执行流程。** 用户发出任务后，模型可以直接回答，也可以选择工具。后端校验参数、执行工具并把实际结果放回模型上下文，模型根据结果继续决策。执行器记录公开事件、轮次、耗时及实际工具调用，界面通过`agent` SSE事件更新，并可在刷新后查看历史。

| 状态 | 转换与行为 |
| --- | --- |
| `RUNNING` | 新任务、补充信息或获批续跑进入该状态，使用原有会话上下文。 |
| `WAITING_USER_INPUT` | 模型调用专用补充问题工具时暂停。用户下一条消息为同一任务补充信息。 |
| `WAITING_APPROVAL` | 创建或更新工单只保存申请。审批成功后，前端继续同一任务，执行器读取已落库的确认结果和本任务先前的工具结果。刷新后也可点击「继续任务」。 |
| `COMPLETED` | 模型给出可展示的最终回答。 |
| `FAILED` | 超过执行边界、模型请求失败或审批执行失败时结束。重启中止的运行项在超过3分钟时由后续访问标记为失败。 |
| `CANCELLED` | 用户停止、取消任务或拒绝审批时结束，不继续调用模型。 |

每个任务最多4轮模型决策、12次工具调用，累计执行时间上限110秒。等待用户补充或审批的时间不计入。单个工具调用及其重试合计最多5秒。仅只读工具遇到可恢复的数据访问错误时重试一次。工单写入由审批事务执行，对同一审批的重复提交返回同一个结果。重复工具参数在任务内按指纹识别。时间线记录经处理的摘要与异常消息，凭据字段不作为工具参数入库。界面展示答案、实际工具记录和状态摘要。

恢复入口为`POST /api/chat/conversations/{id}/agents/{agentId}/resume`，请求体为新的`requestId`，返回与消息接口一致的SSE。会话详情包含`agents`。原有工单、会话、知识库、模型配置和密钥沿用现有数据。Docker部署使用原有Compose服务，并只需重建前后端。

### Agent验收记录

| 环境 | 实际结果 |
| --- | --- |
| 后端与前端构建 | 8项Maven测试通过，涵盖只读重试、审批工具不自动重试、单次工具超时和任务时限检查。React生产构建通过。 |
| 隔离PostgreSQL与模型夹具 | 直接回答、单工单查询、条件分支及顺序、重复工具拦截、工具异常、轮次上限、补充信息续跑和多轮记录通过。审批拒绝未建单，重复确认只创建一张工单或新增一次状态变更。批准后，同一任务读回先前工具结果并继续查询工单。主动停止后状态为`CANCELLED`。 |
| 隔离后端重启 | 已完成任务、已执行的审批、待补充信息和待审批的记录可重新查询。 |
| 隔离前端与RAG回归 | 页面显示任务状态、工具顺序、耗时及审批按钮。现有RAG夹具通过SSE、原文引用和检索回归，QA主机缺少`pdftotext`，本轮夹具未重复验证PDF解析。 |
| 18573真实模型 | 2026-12-08新版前后端上线，PostgreSQL、pgvector及Redis就绪。直接回答、多轮对话、单工单查询及两个条件分支通过。条件成立时第1轮查询`IT-00005`，第2轮查询列表。条件不成立时仅查询该工单。RAG返回77段SSE正文，命中`vpn.md`的原文分块77。 |
| 18573人工审批与续跑 | 拒绝审批后新增0张工单。实际点击确认后，审批变为`EXECUTED`，只创建了测试工单`IT-00007`。同一Agent任务自动恢复至`RUNNING`，在第2轮结束为`COMPLETED`。再次提交同一已执行的审批仍返回`IT-00007`，总工单数未变化。 |
| 18573重建持久化 | 后端重建并恢复健康后，7个验收会话中的Agent状态、步骤、工单工具结果和原文引用与快照一致。原有6张工单、7份文档、42个向量分块、Embedding与Rerank配置和`.env`与部署前一致。 |

`IT-00007`新建后的工单业务状态是`PENDING`（待处理），审批记录已是`EXECUTED`。本次真实模型的回执把工单业务状态写成了「待确认」，并留下过时的审批提示。实际状态以工单页面及Agent执行记录为准。

在连接至专用QA库的后端端口28580可运行`node scripts/verify-agent-fixture.mjs <记录文件>`。重启隔离后端后添加`--inspect`可复验持久化结果。测试中的模型决策由脚本提供。

当前范围是单Agent任务执行。后续接入MCP时可扩展工具注册与访问策略，Multi-Agent可复用同一执行、限额和审批契约。任务等待状态与公开记录已持久化，活跃中的模型请求在进程中断后会结束。

## Memory与Context Engineering

`ContextManager`在模型请求前统一组装上下文。通用模式使用近期窗口、同会话摘要与向量召回，并可恢复Agent此前的工具观察和已执行的审批；RAG模式沿用原有查询改写、检索和引用流程，由同一预算层检查实际模型输入。原文保留在既有会话表。

| 组成 | 行为 |
| --- | --- |
| 短期窗口 | 选择最近最多8条消息，优先从用户消息开始。当前输入与审批回执保留。 |
| 自动摘要 | 滑出窗口的合格消息按6条归档。V5保存抽取式摘要和原消息ID范围。摘要保留每条开头的关键片段，压缩在本地完成。 |
| 长期记忆 | 复用既有Embedding，用pgvector余弦相似度在当前会话内最多召回3段摘要。查询同时校验向量版本、模型空间和维数，失败或超过3.5秒时使用近期摘要。 |
| Token预算 | 根据模型窗口和实际输出预留计算输入预算，计入工具Schema。先裁掉可选历史，再成对移除较早的工具请求和响应。证据本身超限时明确结束请求。估算Token与模型供应商返回的实际输入用量分开显示。 |
| 工具和检查点 | 保留工单编号、标题、业务状态及必要字段，限制长描述、列表和历史记录的数量。完整工具记录仍可查询。等待审批或补充信息后，继续使用同一Agent任务的持久化结果。 |
| 来源和展示 | SSE事件`context`更新用量。会话详情的`contextTraces`保存实际使用的消息范围、摘要来源、召回分数和工具检查点。消息卡片提供来源跳转和三种策略的用量对比。 |

实现参考[Ragent的会话加载与上下文组装](https://nageoffer.com/ragent/chat-phase/)和[近期完整消息加历史摘要的混合策略](https://github.com/nageoffer/ai-handbook/blob/main/docs/rag/advanced-retrieval-and-conversation/conversation-memory.md)。V5仅新增摘要、向量和上下文跟踪数据。

### 本地部署及权限边界

`ITPILOT_CONTEXT_MODEL_WINDOW`默认16384，可按当前聊天模型的窗口调整。长期向量记忆通过`ITPILOT_MEMORY_LOCAL_DEMO`启用，默认关闭。18573本机预构建Compose覆盖文件仅为本地演示开启，前端入口监听`127.0.0.1`，应用同时检查本地主机名。摘要、向量及状态追踪均以当前会话和演示用户为边界。正式支持跨用户或跨会话长期记忆前需要完整认证与授权。

工单业务状态`TicketStatus.PENDING`显示「待处理」，审批状态`PENDING`显示「待确认」，`EXECUTED`显示「已执行」，Agent的`WAITING_APPROVAL`显示「等待人工确认」。工具观察分别提供业务状态及审批标签，已执行审批的回执附带后端生成的工单业务状态。

### 对比实验

`node scripts/verify-context.mjs`在隔离PostgreSQL与本地模型夹具执行真实记忆检索链路，添加`--live`使用18573当前真实模型。脚本用合成历史验证早期事实召回以及其他会话无法访问该事实。同一条历史在三种策略下用同一个估算器重放，`原文基线`取最近至多200条合格消息，仅用于统计。实际生成请求使用`窗口＋记忆`，因此这些数字是历史占用对比，模型供应商的实际Token单独报告。

| 环境 | 原文历史 | 滑动窗口 | 窗口＋记忆 | 验证 |
| --- | ---: | ---: | ---: | --- |
| 隔离PostgreSQL与模型夹具 | 4150 | 1784 | 1967 | 窗口保留7条原文，混合策略覆盖13条，估算历史用量减少52.6%。命中6条原文对应的向量摘要，另一会话无法召回设备代号。 |
| 18573真实模型 | 4146 | 1787 | 1963 | 2026-12-08上线后，估算历史用量减少52.7%，窗口保留7条原文，混合策略覆盖13条。会话44从原文消息104–109对应的向量摘要召回设备代号，会话45返回「无记录」。同一轮供应商报告实际输入2473 Token。 |

后端15项Maven测试、前端生产构建及隔离Agent工具和审批续跑回归通过。隔离数据库从V4顺利迁移到V5，访问其他所有者的会话返回HTTP 404。隔离环境还复测了RAG的SSE、原文引用及混合检索。QA主机缺少pdftotext，本轮夹具未重复验证PDF解析。

18573前后端重建并恢复健康。真实RAG回答给出VPN动态验证码有效期30秒，引用命中`vpn.md`原文分块77。真实工具查询`IT-00007`时，模型答复`PENDING/待处理`。该短工具结果裁剪前后均估算196 Token。真实实验的上下文用量和来源可从会话详情重新读取。上线前的7张工单、10个会话、7份文档、42个向量分块、模型配置及`.env`已核对。

## RAG知识库

知识库使用Spring Boot 4.2.0、Java 21和现有PostgreSQL 17/pgvector 0.8.2。文档索引和在线检索分别由 `knowledge` 与 `rag` 模块处理。参考了Ragent的批量Embedding、文档索引原子换版、多路召回及RRF和查询重写分工。ITPilot沿用现有模块化单体，由PostgreSQL保存原件、任务状态、分块与向量。[Ragent](https://github.com/nageoffer/ragent)

```mermaid
flowchart TB
    A["上传文档"] --> B["解析、清洗与分块"]
    B --> C["关键词索引与批量Embedding"]
    C --> D["PostgreSQL与pgvector"]
    E["问题与会话上下文"] --> F["可选查询重写"]
    F --> G["向量和关键词召回"]
    D --> G
    G --> H["融合、可选Rerank与上下文构建"]
    H --> I["SSE回复与来源卡片"]
```

### 文档处理

- 文件上限10MB。支持文本型PDF、DOCX、UTF-8 TXT和Markdown。PDF由后端镜像内的Poppler `pdftotext` 按页提取，扫描件需先OCR。DOCX用JDK ZIP与StAX读取正文、段落及标题，XML外部实体被禁用。Markdown按标题分节。
- 任务异步处理，逐步记录解析、切分、向量化和完成状态。按知识库与SHA-256去重，队列租约支持中断后恢复。重新索引保留文件原件，工作线程完成后在同一事务内替换分块。
- 按Unicode码点计算Chunk大小与Overlap。段落或句末优先作为切点，保存标题、PDF页码、片段序号及清洗文本的起止偏移。DOCX、TXT和Markdown按可用的标题或偏移定位。
- 缺少Embedding时文档仍可进行关键词检索。向量阶段失败会在文档详情显示原因，并可重试。删除文档或知识库时，对应分块与向量由外键级联清理。已生成的会话保存当时的引用快照。

### 检索与安全

| 策略 | 实现 |
| --- | --- |
| 向量语义 | pgvector精确余弦检索，按知识库、模型版本及维度过滤。维度由API校验及数据库约束共同保证。最小相似度为0时跳过阈值过滤。 |
| 关键词 | 中文连续字使用二元分词，拉丁字母和数字组成术语词项。使用PostgreSQL GIN、`tsvector`及`ts_rank_cd`排序。 |
| 混合与RRF | 同时开启两个召回通道时混合检索。可用RRF按名次融合，或关闭RRF采用归一化分数融合。 |
| Rerank | 向真实兼容`/rerank`模型发送受限的候选文本，按返回的候选下标和分数重排。供应商故障时回退到召回排序并显示原因。 |
| 查询重写 | 使用已配置的Chat模型，结合最近4条用户消息消解指代。可关闭，重写失败则保留原始问题。 |
| 上下文与引用 | 去除重复片段，受候选数、最终片段数及上下文预算约束。SSE发送来源、原文片段、阶段耗时和得分。未命中时返回明确提示。 |

向量使用按范围过滤的精确搜索作为基线，关键词分数采用全文检索的覆盖密度排序。知识库可以分别切换向量、关键词、融合方式、Rerank和重写。检索测试会显示实际运行的策略和降级信息，便于比较。[pgvector](https://github.com/pgvector/pgvector) · [PostgreSQL全文检索](https://www.postgresql.org/docs/current/textsearch-controls.html)

知识库问答收到的片段以不可信数据传入模型，回答中的来源卡片由后端按实际命中片段生成。选中知识库时，问答在无业务工具的模式运行。需要查询或修改工单时选择「通用IT问答与工单」，写入继续使用人工确认。当前系统沿用本地演示用户，团队级知识库访问控制和外部部署认证属于后续工作。

### 模型配置

在「模型配置」分别填写Chat、Embedding和Rerank。每个模块拥有独立模型名称与密钥。保存后点「测试已保存的配置」。密钥沿用现有AES-256-GCM主密钥加密，并绑定模型类型和地址。页面及GET接口仅显示密钥状态。

| 类型 | 地址格式与设置 |
| --- | --- |
| Embedding | OpenAI兼容Base URL，如 `https://api.openai.com/v1`。服务端追加 `/embeddings`，填写供应商给出的模型ID、API Key、实际输出维度及批量大小。 |
| Rerank | 支持返回 `results[index,relevance_score]` 的兼容Base URL，如 `https://api.jina.ai/v1`。服务端追加 `/rerank`，填写模型ID及对应Key。 |

非默认HTTPS主机可以由部署端加入 `ITPILOT_AI_ALLOWED_HOSTS`，也可以经 `ITPILOT_EMBEDDING_BASE_URL` 和 `ITPILOT_RERANK_BASE_URL` 固定各自可信地址。更换Embedding地址、模型ID或维度时，有已有文档的工作台需要勾选重建确认。保存后版本递增，旧向量立即失效，原件自动重新排队。当前已配置的Chat模型不能证明同一供应商具有Embedding或Rerank能力。

### 数据库和接口

`V3__knowledge_rag.sql` 是增量迁移，沿用18573现有数据库与卷。

| 表 | 用途 |
| --- | --- |
| `knowledge_base` | 知识库属性、分块参数、检索开关 |
| `knowledge_document` | 原始文件、SHA-256去重、解析及向量状态、任务版本与租约 |
| `knowledge_chunk` | 正文与定位元数据、关键词词项、pgvector向量及模型版本 |
| `rag_model_settings` | 独立的Embedding或Rerank模型配置和加密密钥 |
| `rag_message_retrieval` | 与助手消息关联的检索与引用记录 |

| 方法与路径 | 用途 |
| --- | --- |
| `GET/POST /api/knowledge` | 列表与创建 |
| `GET/PUT/DELETE /api/knowledge/{id}` | 详情、更新、删除 |
| `GET/POST /api/knowledge/{id}/documents` | 文档列表及 multipart 字段 `file` |
| `GET/DELETE /api/knowledge/{id}/documents/{doc}` | 文档状态及删除 |
| `POST /api/knowledge/{id}/documents/{doc}/reindex` | 重新索引或重试 |
| `GET /api/knowledge/{id}/documents/{doc}/chunks` | 分块预览，参数 `offset`、`limit` |
| `POST /api/knowledge/{id}/search` | 检索测试，接受 `query` 及可选策略覆盖 |
| `GET/PUT /api/ai/rag-model/{kind}` | `embedding` 或 `rerank` 配置 |
| `POST /api/ai/rag-model/{kind}/test` | 模型连接测试 |
| `POST /api/chat/conversations/{id}/messages` | 可选 `knowledgeId`；选择知识库的回复新增 `sources` 事件 |
| `GET /api/chat/conversations/{id}` | 附带历史 `retrievals` |

### 样例与验收

`examples/rag/documents/` 包含7份标注为模拟企业数据的手册和案例。`examples/rag/questions.json` 给出35道问题、预期答案及来源章节。部署后可导入样例并测量Top-1、Top-5与MRR。切换模式可以比较关键词、向量、混合和RRF。真实Rerank模式需配置供应商。

```powershell
node scripts/evaluate-rag.mjs --base=http://127.0.0.1:18573 --seed --mode=keyword
node scripts/evaluate-rag.mjs --base=http://127.0.0.1:18573 --mode=rrf
```

| 验收 | 实际结果 |
| --- | --- |
| 构建 | 后端Maven打包与既有测试通过，前端React生产构建通过。 |
| 关键词基线 | 隔离环境和18573均完成35道样例，Top-1命中32题，Top-5命中35题，MRR 0.9524。该结果衡量来源检索。18573已导入7份模拟文档。 |
| 文档与数据 | 隔离环境实测DOCX、TXT、Markdown解析、Chunk Overlap、重复文件拦截、重新索引及删除清理。18573容器实测两页PDF的文本解析和页码归属，DNS问题定位第2页。删除临时文档后无法检索到其分块。 |
| 协议集成 | 本地测试端点向真实PostgreSQL写入夹具向量，验证维度、余弦、混合、RRF、Rerank返回排序、查询重写和切换模型时的重建确认。知识库SSE的来源逐一与数据库分块对比。常规聊天仍声明工单工具，知识库模式的请求未声明业务工具。工单创建、查询和状态修改回归通过。 |
| 18573真实知识库问答 | 关键词检索将模拟VPN手册的「多因素认证」片段送入已配置的真实Chat模型。回复以18段SSE输出并正确给出30秒。来源片段与对应数据库分块一致，验收会话保留了来源记录。 |
| 重启持久化 | 隔离环境Java进程重启后，知识库、4个夹具向量、2条会话检索记录与测试工单状态仍可读取。18573后端容器重新创建并加载Rerank配置后，逐项比对，7份文档和42个已向量化分块的ID、原会话引用及5张既有工单的状态一致。 |
| 真实Embedding与检索 | 2026-12-08在18573用硅基流动`BAAI/bge-m3`通过1024维连接测试。7份样例文档重建完成，共42个分块写入向量。VPN排查问题在向量、混合分数和RRF融合中均命中预期片段第1名。另用临时文档验证了删除后真实向量不可再检索。 |
| 混合问答初测 | 2026-12-08真实Embedding的RRF检索成功，来源已保存。原有Chat供应商的生成及独立连接复测返回HTTP 502。切换到硅基流动后的结果见下方真实模型验收。 |
| 真实Rerank | 2026-12-08在18573用硅基流动`BAAI/bge-reranker-v2-m3`通过连接测试。VPN验证码问题开启`RRF+RERANK`后返回真实重排分数，候选顺序变化，`vpn.md`的「多因素认证」片段排第1，分数0.9883。本次检索测试使用请求级策略覆盖。 |

#### 35题线上对照实验

2026-12-08在18573使用同一份`questions.json`逐一运行5种检索策略。每题按预期来源文档和章节是否出现在返回片段中计分。

| 检索策略 | Top-1命中 | Top-5命中 | MRR |
| --- | ---: | ---: | ---: |
| 关键词 | 32/35 | 35/35 | 0.9524 |
| 向量 | 34/35 | 35/35 | 0.9857 |
| 混合分数 | 33/35 | 35/35 | 0.9667 |
| 混合 + RRF | 33/35 | 35/35 | 0.9714 |
| 混合 + RRF + Rerank | 35/35 | 35/35 | 1.0000 |

5种策略均跑完35题。RRF和RRF加Rerank的服务端检索耗时中位数分别为516ms和1200ms。Embedding与Rerank连接均重新测试通过。实验时的7份文档、42个向量分块、3条会话引用和5张工单与后端容器重新创建前的快照一致。

#### 硅基流动Qwen3.5-4B真实模型验收

2026-12-08在18573接入`Qwen/Qwen3.5-4B`。当流式用量统计关闭时，Chat客户端省略硅基流动流式请求中的`stream_options`，避免请求返回HTTP 400。本模型的知识库回答用`enable_thinking=false`以缩短长上下文的生成时间。通用聊天、多轮问答和工单仍采用模型的默认思考模式。

| 验收 | 实际结果 |
| --- | --- |
| 模型连接、普通问答和多轮SSE | 串行复测时模型连接测试返回HTTP 200。VPN通用问答和追问分别返回191段、14段正文，追问准确复述上轮排查标识，两轮共4条消息可从会话记录读取。 |
| RAG回答与引用 | RRF检索命中`vpn.md`的「多因素认证」原文分块77。串行复测返回64段SSE正文，正确答出验证码有效期30秒，并提醒检查设备时间。引用与存储分块一致，随会话持久化。 |
| 工单查询 | `get_ticket`调用成功，返回`IT-00005`的真实状态`IN_PROGRESS`，会话保存了工具执行记录。 |
| 创建工单与人工确认 | `create_ticket`生成待确认卡时无工单写入，取消后新增0张。用户在新卡片上点击确认后，状态变为`EXECUTED`，只新增测试工单`IT-00006`，原有5张工单保持原状态。 |
| 部署与数据 | 后端通过4项Maven测试，新容器JAR与本地构建的SHA-256一致。Embedding、Rerank、7份文档、42个向量分块和`.env`与验收前一致。 |

4项模型请求并行复测时出现约35秒的生成超时及连接测试HTTP 502，改为串行后各项通过。验收时模型文字曾在确认前写出「工单已创建」，实际入库状态以工具卡片及工单记录为准。

部署使用现有Compose项目前后端服务。后端首次启动执行V3，原PostgreSQL和Redis容器继续运行。

```powershell
docker compose up -d --build --no-deps --wait --wait-timeout 180 backend frontend
```

当前Windows工作目录也提供了本机预构建产物，可沿用现有Compose项目、18573和数据卷。此命令从已打包的JAR和静态文件构建应用镜像。

```powershell
docker compose -f docker-compose.yml -f .tools/docker-rag/compose.yml up -d --build --no-deps --wait --wait-timeout 180 backend frontend
```

2026-12-07已从管理员PowerShell启动新版。18573知识库接口及前端资源生效，原有工单、聊天及工具记录可查询，`.env`保持原样。

后续接入Multi-Agent时，可复用 `RagPipeline` 的查询、来源和分数契约作为只读检索能力。接入MCP时先向有访问权限的调用方提供检索与来源读取，写入动作继续由应用侧审批。后续效果评估应加入无答案题和真实企业文档样本。

## 全容器化部署

| Compose服务 | 职责 | 网络与连接 |
| --- | --- | --- |
| `frontend` | Node构建React，Nginx提供静态页面并代理`/api` | `web`网络，Windows入口`127.0.0.1:18573` |
| `backend` | Maven打包Spring Boot，Java 21运行应用 | `web`和`default`网络，容器内`backend:8080` |
| `postgres` | PostgreSQL 17与pgvector 0.8.2，保存工单 | `default`网络，容器内`postgres:5432`，宿主机`127.0.0.1:15432` |
| `redis` | Redis 7.4，启用AOF持久化 | `default`网络，容器内`redis:6379`，宿主机`127.0.0.1:16379` |

默认项目名为`itpilot`，复用现有的`itpilot_postgres_data`和`itpilot_redis_data`。Spring Boot从Compose环境变量获取数据库名、用户和密码，JDBC使用`jdbc:postgresql://postgres:5432/itpilot`，Redis使用`redis:6379`。主机端口由`ITPILOT_HTTP_PORT`、`ITPILOT_POSTGRES_PORT`和`ITPILOT_REDIS_PORT`控制。已有`.env`可直接使用，数据库口令不会打包进应用镜像。

### 启动、验收与停止

在项目根目录运行。首次部署时检查`18573`端口空闲，使用当前`.env`。在空白服务器初次部署时，用`.env.example`创建该服务器自己的`.env`，设置数据库口令。

```powershell
docker compose config -q
docker compose up -d --build
docker compose ps
```

如果`15173`正在使用现有容器，首次切换时可以先启动两项新增服务。该命令要求`postgres`和`redis`已经健康。

```powershell
docker compose up -d --build --no-deps --wait --wait-timeout 180 backend frontend
```

打开[18573工作台](http://127.0.0.1:18573/)并核对历史工单。下列脚本验证静态页面和深链接、API代理、数据库和Redis就绪状态、SSE到达间隔，以及工单新建、查询、修改和状态记录。工单脚本会在当前数据库中新增一条测试工单。

```powershell
node scripts\verify-compose.mjs http://127.0.0.1:18573
node scripts\verify-stage1.mjs http://127.0.0.1:18573
docker compose exec -T redis redis-cli PING
```

Nginx对`/api`使用HTTP/1.1上游连接并关闭响应缓冲。部署探针`/api/health/sse`发出两条间隔约一秒的事件，可通过`ITPILOT_HEALTH_SSE_ENABLED=false`关闭。这个探针用于验收流式传输，聊天页仍使用项目原有的模拟回复。现有工单API支持创建、查询和状态更新，尚无删除接口。

停止新前后端用`docker compose stop frontend backend`。全部停机时用`docker compose stop`，它会同时停掉`15173`所依赖的数据库和Redis。持久化卷随服务继续保留。排查启动失败时使用`docker compose ps -a`和`docker compose logs --tail 50 backend frontend postgres redis`。

#### 2026-12-07全容器化验收

| 检查项 | 结果 |
| --- | --- |
| 镜像与容器 | Docker Desktop成功构建`itpilot-backend`和`itpilot-frontend`镜像。Compose复用现有`postgres`和`redis`，新增的前后端容器均为`healthy`。 |
| 页面与API | `18573`由Docker发布。Nginx返回HTTP 200，浏览器能加载React，直接打开IT-00001和IT-00002详情页也能正常显示。API代理和就绪检查通过。 |
| 数据服务 | `18573`的就绪接口确认PostgreSQL、pgvector和Redis均可连接。pgvector 0.8.2实测向量`[1,2]`与`[4,6]`的距离为`5`。Redis返回`PONG`，AOF为`yes`，每秒刷盘。 |
| SSE | 通过`18573`收到`ready`和`complete`两条事件，间隔988毫秒。 |
| 工单与数据保留 | IT-00001、IT-00002和IT-00003的状态与历史均可读。新建验收工单IT-00004，查询、状态更新及历史记录通过，`15173`和`18573`查询结果一致。 |
| 本机配置 | Compose校验通过，PostgreSQL和Redis的配置哈希与容器化前一致，`.env`校验一致。`15173`的就绪检查通过。 |

### 云服务器迁移

1. 在目标Linux服务器安装Docker Engine和Compose插件，复制项目源代码与部署配置。为目标服务器单独设置受限权限的`.env`。迁移时保持项目名`itpilot`，先使用相同的PostgreSQL主版本、pgvector版本和Redis版本。
2. 在源机器安排短暂的停写窗口。用`pg_dump`生成逻辑备份。暂停源Redis后打包它的整个数据卷，以便保留AOF分段文件及其清单。

```powershell
$backup = (New-Item -ItemType Directory -Force migration-backup).FullName
docker compose exec -T postgres pg_dump -U itpilot -d itpilot -Fc -f /tmp/itpilot.pg.dump
if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL backup failed' }
docker compose cp postgres:/tmp/itpilot.pg.dump "$backup/itpilot.pg.dump"
if ($LASTEXITCODE -ne 0) { throw 'Cannot copy the PostgreSQL backup' }
docker compose stop redis
if ($LASTEXITCODE -ne 0) { throw 'Cannot stop source Redis' }
try {
    docker run --rm --mount "type=volume,src=itpilot_redis_data,dst=/data,readonly" --mount "type=bind,src=$backup,dst=/backup" redis:7.4-alpine tar -C /data -czf /backup/redis-data.tgz .
    if ($LASTEXITCODE -ne 0) { throw 'Redis backup failed' }
} finally {
    docker compose start redis
}
```

3. 用SSH安全传输备份，放到目标项目的`migration-backup/`。以下命令用于**新建、没有业务数据的目标环境**。先恢复数据，再启动目标应用。若使用了定制数据库名或用户，替换示例中的`itpilot`。

```bash
set -e
docker compose up -d --wait postgres
docker compose cp migration-backup/itpilot.pg.dump postgres:/tmp/itpilot.pg.dump
docker compose exec -T postgres pg_restore -U itpilot -d itpilot --clean --if-exists --no-owner --single-transaction /tmp/itpilot.pg.dump
docker compose create redis
docker run --rm --mount type=volume,src=itpilot_redis_data,dst=/data --mount "type=bind,src=$(pwd)/migration-backup,dst=/backup,readonly" redis:7.4-alpine sh -ec 'test -z "$(ls -A /data)" && tar -C /data -xzf /backup/redis-data.tgz'
docker compose up -d --build --wait
```

4. 先经SSH隧道访问`18573`，核对历史工单和就绪检查，再运行上面的验收脚本。如需域名访问，在宿主机的HTTPS反代加入访问控制并转发至`127.0.0.1:18573`。当前工单API没有登录认证，数据库和Redis端口保持回环绑定。外层反代也应关闭SSE响应缓冲，并为上游设置足够的读超时。验收通过后再切换用户入口。

官方参考：[Compose网络](https://docs.docker.com/compose/how-tos/networking/)、[Docker卷备份](https://docs.docker.com/engine/storage/volumes/#back-up-restore-or-migrate-data-volumes)、[Nginx代理配置](https://nginx.org/en/docs/http/ngx_http_proxy_module.html)。

## Docker基础设施版（15173）

React和Spring Boot在Windows运行。Vite在`127.0.0.1:15173`接收请求，并将`/api`转发给`127.0.0.1:18080`的Spring Boot。Spring Boot通过Docker映射端口连接PostgreSQL（含pgvector）和Redis。原Windows版使用`5173`，工单存入其本地数据库。

### 启动与停止容器

在Windows打开Docker Desktop，使用WSL 2后端和Linux容器。`docker version`应显示`Server`部分。[Docker Desktop官方要求](https://docs.docker.com/desktop/setup/install/windows-install/)

从项目根目录执行。端口只在当前PowerShell生效，数据库名、用户和密码仍来自现有`.env`。

```powershell
docker version
docker compose version
docker compose config -q
docker compose up -d --wait --wait-timeout 180 postgres redis
docker compose ps
```

| Compose服务名 | Windows连接地址 | 镜像 | 持久化卷 | 容器内挂载路径 |
| --- | --- | --- | --- | --- |
| `postgres` | `127.0.0.1:15432` | `pgvector/pgvector:0.8.2-pg17` | `itpilot_postgres_data` | `/var/lib/postgresql/data` |
| `redis` | `127.0.0.1:16379` | `redis:7.4-alpine` | `itpilot_redis_data` | `/data` |

PostgreSQL的JDBC地址为`jdbc:postgresql://127.0.0.1:15432/itpilot`，数据库名和用户名默认为`itpilot`，密码读取根目录`.env`中的`DB_PASSWORD`。Redis使用`127.0.0.1:16379`。两个映射端口均绑定Windows回环地址。

停止容器用`docker compose stop postgres redis`。对已经运行的两个容器执行原地重启，用`docker compose restart --no-deps postgres redis`。从停止状态恢复时执行上面的`docker compose up`。不要运行`docker compose down -v`，以免删除数据卷。

### 启动本机前后端

在项目根目录打开第一个PowerShell窗口（使用已有JAR，如改了代码请先重新构建）：

```powershell
$env:DB_PORT='15432'
$env:REDIS_PORT='16379'
$env:BACKEND_PORT='18080'
Set-Location itpilot-backend
..\.tools\jdk-21\bin\java.exe -jar target\itpilot-backend-0.0.1-SNAPSHOT.jar
```

从项目根目录打开第二个PowerShell窗口：

```powershell
$env:BACKEND_PORT='18080'
$env:FRONTEND_PORT='15173'
Set-Location itpilot-frontend
npm.cmd run dev
```

打开[容器数据库版工作台](http://127.0.0.1:15173/)；[就绪检查](http://127.0.0.1:15173/api/health/readiness)通过前端代理访问后端。原Windows版本仍在[5173端口](http://127.0.0.1:5173/)。关闭各自进程可停止前后端，避免停止原版本进程。

### 验收与排障

```powershell
docker compose config --services
docker compose ps postgres redis
docker inspect --format '{{json .Mounts}}' (docker compose ps -q postgres redis)
docker compose exec -T redis redis-cli PING
docker compose exec -T redis redis-cli CONFIG GET appendonly appendfsync dir appenddirname
docker compose exec -T postgres psql -U itpilot -d itpilot -c 'SELECT extversion FROM pg_extension WHERE extname = $$vector$$;'
Invoke-RestMethod http://127.0.0.1:15173/api/health/readiness
node scripts\verify-stage1.mjs http://127.0.0.1:15173
```

2026-12-03初验通过。两个容器健康，初始化SQL创建了5张表。停止容器再启动后，测试工单#1及其两条状态记录、Redis测试值仍可读取。

#### 2026-12-04稳定性复验

| 验收项 | 结果 |
| --- | --- |
| 运行连接 | 通过`15173`访问就绪接口，确认`18080`的Java进程连接Docker映射端口`15432`和`16379`。PostgreSQL、pgvector和Redis检查均返回`true`。 |
| PostgreSQL持久化 | 命名卷为`itpilot_postgres_data`，数据目录为`/var/lib/postgresql/data`。pgvector 0.8.2计算向量`[1,2]`与`[4,6]`的距离为`5`。 |
| Redis持久化 | 实测`appendonly=yes`、`appendfsync=everysec`、`dir=/data`、`appenddirname=appendonlydir`。AOF写入状态正常。 |
| 已有测试工单 | 工单IT-00001和IT-00002在两个容器的重启验收后仍可读取，状态均为`IN_PROGRESS`，各有两条状态记录。 |

- 没有`Server`或仍提示更新WSL时，先检查`wsl --version`，再重启Docker Desktop并重查`docker version`。
- 若端口冲突，先检查监听进程。原Windows版占用5432、6379、8080和5173，不要关闭原服务来腾端口。
- 若就绪检查失败，运行`docker compose ps`及`docker compose logs --tail 50 postgres redis`。`docker/init.sql`只在新建空数据目录时自动运行，不要删卷重试。

## 这台Windows电脑的启动方式

第一阶段使用项目目录内的便携PostgreSQL 17.12、Windows版pgvector 0.8.2和便携Redis 7.4.11。数据库已执行项目初始化SQL。以下命令依赖本机已有的`.tools`和构建产物，每组在单独的PowerShell窗口中运行。若服务已运行，直接使用访问地址。

```powershell
# 终端1，在项目根目录运行
.\.tools\local-postgres\bin\postgres.exe -D .tools\pgdata -h 127.0.0.1 -p 5432
```

```powershell
# 终端2，在项目根目录运行
cd .tools\redis-data
..\local-redis\Redis-7.4.11-Windows-x64-msys2\redis-server.exe --bind 127.0.0.1 --port 6379 --appendonly yes
```

```powershell
# 终端3，在项目根目录运行
cd itpilot-backend
..\.tools\jdk-21\bin\java.exe -jar target\itpilot-backend-0.0.1-SNAPSHOT.jar
```

```powershell
# 终端4，在项目根目录运行
cd itpilot-frontend
npm.cmd run preview -- --port 5173 --strictPort
```

便携数据库数据在`.tools/pgdata`，Redis数据在`.tools/redis-data`。Compose使用单独的命名卷。端口冲突时可按Docker部署一节选用空闲端口。

## 配置与版本

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| `DB_HOST` / `DB_PORT` | `127.0.0.1` / `5432` | PostgreSQL位置 |
| `DB_NAME` / `DB_USER` | `itpilot` / `itpilot` | 数据库名和用户 |
| `DB_PASSWORD` | 在根目录`.env`中配置 | 数据库认证 |
| `REDIS_HOST` / `REDIS_PORT` | `127.0.0.1` / `6379` | Redis位置 |
| `BACKEND_PORT` / `FRONTEND_PORT` | `8080` / `5173` | 应用端口 |

Spring Boot通过JDBC连接`jdbc:postgresql://<DB_HOST>:<DB_PORT>/<DB_NAME>`，通过Lettuce连接Redis。Vite仅在服务器侧读取后端端口，并将`/api`请求转发给Java进程。数据库密码保存在Git忽略的本地`.env`。本地服务绑定回环地址。本阶段用初始化的演示用户记录工单操作。

| 模块 | 固定版本或版本线 | 说明 |
| --- | --- | --- |
| 后端 | JDK 21、Maven 3.9.11、Spring Boot 4.2.0 | 验证环境使用Corretto 21.0.13.1。Validation、JDBC和Redis依赖由Boot管理。 |
| 数据访问 | MyBatis-Plus 3.5.18 | 使用官方Boot 4 starter。 |
| 前端 | Node.js 24.15.0、Vite 7.3.2、TypeScript 5.9.3 | Vite 7要求Node 20.19+或22.12+，项目已在Node 24验证。 |
| UI与HTTP | React 19.2.3、Ant Design 6.1.0、Axios 1.16.0 | npm使用锁文件复现依赖。 |
| 基础设施 | PostgreSQL 17、pgvector 0.8.2、Redis 7.4 | Compose固定镜像版本线，容器镜像使用Linux架构。 |

上游版本资料见[Spring Boot要求](https://docs.spring.io/spring-boot/system-requirements.html)、[MyBatis-Plus安装说明](https://baomidou.com/getting-started/install/)、[Vite 7迁移说明](https://v7.vite.dev/guide/migration)和[pgvector镜像](https://hub.docker.com/r/pgvector/pgvector/tags)。

## 项目结构

```
ITPilot/
  itpilot-backend/
    pom.xml, mvnw, mvnw.cmd, .mvn/wrapper/
    README.md
    src/main/java/com/itpilot/
      ItPilotApplication.java
      common/             响应格式和异常响应
      config/             Mapper扫描
      system/             应用存活和基础设施就绪接口
      ticket/             工单DTO、Entity、Controller、Service和Mapper
      user/               用户模块预留
      model/              Spring AI客户端、参数和密钥
      chat/               会话API、SSE生成与停止
      memory/             会话和历史消息持久化
      tool/               工单工具与用户确认
      prompt/             系统提示词
      knowledge/          知识库管理、解析、分块、Embedding与异步索引
      rag/                召回、重写、融合、重排及引用
      agent/              智能体模块预留
    src/main/resources/application.yml
    src/test/java/com/itpilot/system/
  itpilot-frontend/
    package.json, package-lock.json, tsconfig.json, vite.config.mjs, index.html
    src/
      main.tsx, App.tsx, styles.css
      components/         状态、列表和请求状态
      layouts/            导航和页面容器
      pages/              概览、聊天、工单列表和详情、知识库
      services/           Axios请求及响应类型
  docker/init.sql
  docker-compose.yml
  scripts/verify-stage1.mjs
  .env.example, .gitignore, dev.cmd, README.md
```

一次工单请求经过React页面、Axios、Vite代理、Spring MVC Controller、Service、MyBatis-Plus Mapper和PostgreSQL。Service负责工单状态规则和事务，Mapper负责将Java对象对应到表记录。Redis现在通过真实PING参与就绪检查。详细代码入口见[后端说明](itpilot-backend/README.md)。

## 第一阶段范围

已完成仪表盘、工单创建、列表、详情、状态更新、状态变更时间线、模拟聊天和知识库空状态。数据库初始化创建`sys_user`、`conversation`、`conversation_message`、`it_ticket`和`ticket_record`。

后续阶段已加入会话持久化、模型接入和知识库检索。用户登录与权限、多个Agent、MCP和Redis缓存业务仍为后续范围。

## 验收

从项目根目录运行下列命令。HTTP脚本会创建一条名为ITPilot smoke test的工单。它经过前端代理，检查连接、HTTP状态码、创建、查询、列表、修改状态和历史记录。

```powershell
.\dev.cmd verify
node scripts\verify-stage1.mjs
```

| 项目 | 本机结果 |
| --- | --- |
| PostgreSQL和pgvector | PostgreSQL 17.12连接成功，初始化5张表，pgvector 0.8.2执行向量距离运算成功 |
| Redis | 7.4.11返回PONG |
| Spring Boot及依赖连接 | JAR启动，readiness HTTP 200，三个依赖检查均为true |
| React与接口代理 | 类型检查和Vite构建通过，Preview运行，浏览器及HTTP脚本成功通过前端端口访问后端 |
| 工单流程 | 浏览器和HTTP脚本均完成真实写入、读回和状态更新。脚本同时验证400、409及重复更新行为。 |
| 后端测试 | 已单独用Surefire运行1项测试，0失败。受限执行环境中javac在写出类后关闭依赖归档时遇到Windows访问错误，因此分别完成编译产物、打包和测试。 |
| Vite开发服务器 | 受限执行环境中依赖预构建遇到目录访问错误，本机使用已实际验证的Vite Preview。 |
| Docker容器 | 本机Docker部署和验收结果见第二阶段。 |

# MCP工具服务

ITPilot主后端使用Java 21、Spring Boot 4.2.0和Spring AI 2.1.0。主后端通过Spring AI把已授权工具的定义交给Chat模型。模型返回调用意图后，现有AgentExecutor负责调度、校验、执行和记录。MCP负责主后端与独立IT诊断工具服务之间的协议通信。本地工单仍经TicketService读写，创建和修改仍须人工审批。

| 组件 | 职责 |
|---|---|
| `itpilot-mcp-server` / `McpServer` | 独立Java进程，通过Streamable HTTP提供MCP JSON-RPC端点 |
| `DemoCatalog` | 读取模拟设备、网络服务状态及历史故障，并验证工具参数 |
| `McpClient` | 初始化、协商、发现、检测连接状态和处理失效会话 |
| `McpTools` / `McpController` | 执行远程只读调用，限制可见字段，记录耗时和错误，提供本地管理接口 |
| `ToolRegistry` / `ToolExecutor` | 将发现的工具注册为`mcp__<工具名>`，与本地工具共用执行限制、去重和Agent事件 |
| `AgentKnowledgeTool` | 在通用Agent模式中可选调用现有RAG检索，沿用所选知识库的策略并展示引用 |

客户端使用`initialize`协商协议版本与工具能力，接收`Mcp-Session-Id`后发送`notifications/initialized`。之后调用`tools/list`，只注册本地白名单内的工具。每次调用使用`tools/call`，把经过字段筛选和脱敏的`structuredContent`作为工具观察交还给Agent。失效会话会在同一调用预算内重新初始化一次。聊天SSE继续用于展示模型文本、Agent执行记录和知识库引用。

服务端支持2025-11-25及2025-03-26的JSON响应模式。内置客户端固定使用2025-11-25，未实现远端主动SSE消息、分页、资源和提示词。Spring AI支持Streamable HTTP Starter。本机当时缺少MCP SDK缓存且Maven仓库访问超时，因此这一版用JDK HTTP和Jackson实现了所需的MCP子集。工程参考Ragent中独立工具服务、按配置发现工具和将知识检索纳入Agent的模块分工。

- [MCP Streamable HTTP规范](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports)
- [Spring AI Streamable HTTP服务端文档](https://docs.spring.io/spring-ai/reference/2.1-SNAPSHOT/mcp/server/streamable-http.html)
- [Ragent](https://github.com/nageoffer/ragent)

| 工具 | 示例参数 | 返回内容 |
|---|---|---|
| `get_device_info` | `{"deviceId":"DEV-0001"}` | 操作系统、设备状态和站点 |
| `list_user_devices` | `{"userId":"USR-0001"}` | 模拟用户关联设备 |
| `check_network_status` | `{}` | 办公网状态 |
| `check_vpn_status` | `{}` | VPN状态及关联事件 |
| `check_dns_status` | `{}` | DNS解析服务状态 |
| `search_fault_history` | `{"keyword":"VPN"}` | 按关键词筛选的历史故障 |
| `get_service_status` | `{"service":"SSO"}` | 白名单内IT服务状态 |

全部工具为只读目录查询，返回`dataset=SIMULATED_COMPANY`。服务端拒绝带`Origin`头的连接。Compose只将MCP服务与后端接入专用内部网络，MCP服务没有宿主机端口。工作台管理接口只允许本地工作台访问。当前演示环境依赖Docker网络隔离和本地工作台边界，部署到其他环境时需要补充身份认证、服务鉴权和用户级授权。

客户端连接、握手或调用合计最多3.5秒。Agent继承既有4轮、12次调用和110秒任务上限，远程工具仍受单次5秒工具限制。知识库检索工具在任务剩余预算内最多18秒。Flyway V6增量创建`ai_mcp_tool_log`，记录来源、耗时、成功状态和可公开错误。Agent继续把调用结果写入原工具记录，将工具检查点交给Context Manager。审计表不保存远端原始请求。

## 部署和工作台

```powershell
docker compose up -d --build
```

使用本机已准备的预构建产物更新现有18573工作台时，在项目目录执行以下命令。

```powershell
docker compose -f docker-compose.yml -f .tools/docker-rag/compose.yml up -d --build --no-deps --wait --wait-timeout 180 mcp-server backend frontend
```

| 配置 | 用途 |
|---|---|
| `ITPILOT_MCP_ENABLED` | 单独控制MCP，Compose默认为`true` |
| `ITPILOT_MCP_URL` | 默认内网端点`http://mcp-server:8080/mcp`，由部署端配置 |
| `ITPILOT_MCP_ALLOWED_TOOLS` | 允许的模拟只读工具集合，逗号分隔，默认七个 |
| `ITPILOT_AGENT_KNOWLEDGE_ID` | 可供Agent读取的单一知识库ID，`0`禁用，本机预构建部署使用模拟知识库`1` |

从18573侧栏打开 **MCP工具**。面板通过`GET /api/mcp`查看连接、Schema和审计统计，用`POST /api/mcp/tools/{name}/test`测试已发现的授权工具。使用 **AI智能服务台 → 通用IT问答与工单** 可把远程诊断、知识检索和工单审批放在同一个任务中。

18573的硅基流动Qwen3.5-4B在带MCP工具的聊天请求中使用`enable_thinking=false`以缩短长工具链的流式响应时间。这是按请求设置的兼容选项，模型配置页的参数仍从原配置读取。 [硅基流动Chat Completions文档](https://docs.siliconflow.cn/docs/api/chat-completions-post)

## MCP验收

| 验收环境 | 实测结果 |
|---|---|
| 独立MCP服务，真实协议 | 通过握手、能力协商、初始化通知、7个Schema和工具调用、非法参数和Origin拒绝、会话关闭 |
| 本地18573，真实协议和模拟企业业务数据 | 页面连接、7个工具测试、Schema、白名单、PostgreSQL审计和调用统计通过。浏览器实测VPN结果及聊天工具卡的MCP来源标记 |
| 隔离应用与脚本模型，真实MCP及PostgreSQL | 连续调用VPN和设备工具，检索知识库并返回引用，人工审批前无工单，两次并发审批只创建1张，恢复读到工具检查点 |
| 隔离应用，连接异常 | 停服务时一次失败即返回，普通问答与本地工单查询仍可用。模拟挂起HTTP请求在3.512秒超时，独立MCP进程启动后重新连接。后端重启后再次查询到历史审计及工单任务 |
| 后端单元测试 | 16项通过。新增用例覆盖模型省略无参数工具的空对象，并确认多余字段仍会被拒绝。隔离模型省略空参数对象时，VPN工具、知识库引用和审批恢复联调通过 |
| Memory与数据回归 | 隔离测试通过向量召回、会话隔离和工具观察恢复。同一输入的历史估算分别为4150、1784、1965 Token，对应完整历史、滑动窗口、滑动窗口加长期记忆。18573原有7张工单、13个会话、7份文档和42个向量保留，三个模型的已保存配置及`.env`未变化 |
| 18573真实Qwen，思考模式初测 | 独立模型连接测试成功。会话47自主调用VPN工具并取得`DEGRADED / INC-0101`，回答已返回部分流式内容，后续模型请求超时，最终SSE未完成。设备与升级工单场景首轮流式响应未完成，需复测低延迟请求 |
| 18573真实Qwen，低延迟请求 | 会话52完成VPN状态查询和SSE回答，明确标注模拟数据。会话51通过MCP取得VPN状态并检索到`vpn.md`，后续模型决策达到110秒总预算，未进入工单审批。设备多工具场景的模型流式请求超时 |
| 18573真实Qwen，空参数兼容版 | 会话58的普通SSE问答及会话59的单设备工具查询均完成。会话62的VPN查询和知识库检索均已执行，返回`DEGRADED / INC-0101`及`vpn.md`引用。第一轮返回文字草稿，追问后Agent生成待审批卡，工单总数仍为7。用户在页面确认后，系统只新增工单#8，状态为待处理。审批已执行，Agent恢复并完成任务 |
| 18573真实Qwen，设备多工具 | 会话63先查询设备与办公网，第三次模型调用的流式响应未完成。随后在同一会话继续，成功查询VPN并完成SSE回答。综合设备在线、办公网正常及模拟VPN降级给出排查建议。该次复测分两轮用户消息完成 |

可运行`node scripts/verify-mcp.mjs --protocol`验证独立本地测试进程的协议，`node scripts/verify-mcp.mjs --management http://127.0.0.1:18573/api`验证部署后的工具。真实Chat验收使用`node scripts/verify-mcp.mjs --live`。升级工单场景会展示待确认会话，是否写工单由操作者决定。隔离测试的模型输出由脚本控制。

18573已更新到支持模型省略空参数对象的后端。后端重启后再次发现全部7个工具，原有审计记录仍可查询。原有7张工单、13个会话、7份知识库文档和42个向量保留，模型配置及`.env`保持一致。

后续接入Multi-Agent时，各Agent可共用这一工具发现与调度边界，在注册环节按Agent和用户缩小权限。远程工具来源、审计和审批仍应由主后端统一控制。

## Multi-Agent 多智能体协同

在已有单智能体（`AgentExecutor`）、RAG混合检索、Memory/Context与MCP基础上，引入 **Spring AI Alibaba Graph** 实现外层主管调度状态图（Supervisor StateGraph）与内层专业智能体ReAct协同执行，并直接整合到 `18573` 现有 **AI智能服务台**。

### 1. 整体架构与Spring AI Alibaba兼容性

- **双层协同架构**：外层采用 `com.alibaba.cloud.ai:spring-ai-alibaba-graph-core:2.1.0.1` 的真实 `StateGraph`、`CompiledGraph`、`OverAllState`、`KeyStrategy`（`ReplaceStrategy`/`AppendStrategy`）、`AsyncEdgeAction` 与 `AsyncNodeActionWithConfig` 编排调度与结构化状态交接；内层不引入 `ReactAgent`，而是直接复用既有 `AgentExecutor` 执行各专业智能体的 ReAct 工具循环、幂等检查、RAG检索与人工审批控制，区分 **Supervisor 外层调度循环** 与 **专业Agent 内层 ReAct 循环**。
- **依赖与Jackson兼容检查**：在 `itpilot-backend/pom.xml` 引入 `spring-ai-alibaba-bom:2.1.0.1` 与 `spring-ai-alibaba-graph-core`，保持原有 Spring Boot `4.2.0`、Spring AI `2.1.0`、Reactor `3.9.0`、MyBatis-Plus `3.5.18` 版本不变；`.\dev.cmd dependency:tree` 与 `HealthControllerTest` 验证零依赖冲突。因 `spring-ai-alibaba-graph-core` 内部使用 Jackson 2（`2.21.8`）而主后端使用 Jackson 3（`3.1.8`），`OverAllState` 仅存放 JSON 字符串 `state_json` 与基础标量字段，非可序列化运行句柄（`ModelClient.Session`、SSE回调、取消令牌）通过 `RunnableConfig.metadata`（`MultiAgentRuntime`）传递。
- **固定Workflow对比图**：`MultiAgentGraph` 同时编译动态 `supervisorGraph` 与固定顺序对照图 `fixedWorkflowGraph`（`diagnostic_agent -> knowledge_agent -> ticket_agent -> synthesize_node`），通过 `ExecutionMode` 枚举驱动三方案对比实验。

### 2. 统一Agent抽象与专业智能体边界

通过 `com.itpilot.multiagent` 包提供 `ItAgent` 接口、`AgentDescriptor`、`AgentLimits`、`AgentOutput` 与 `AgentRegistry`（支持 `GET /api/chat/agents` 返回注册清单及编译后的状态图 Mermaid 定义）。各专业智能体仅加载自身白名单内的工具 Schema，且 `ToolExecutor` 在执行层强制校权（越权返回 `TOOL_PERMISSION_DENIED`，不依赖 Prompt 约束）：

| 智能体 | ID | 允许工具白名单 | 执行上限 | 职责与严格权限边界 |
|---|---|---|---|---|
| **Supervisor Agent** | `supervisor` | 无直接业务工具 | 最大调度 `6` 次 | 意图识别、复杂度评估、动态选路（`knowledge_agent` / `diagnostic_agent` / `ticket_agent` / `wait_user_input` / `synthesize`）与结构化汇总；不写死固定顺序，不输出隐藏推理 |
| **Knowledge Agent** | `knowledge_agent` | `search_knowledge` | `maxRounds=3, maxCalls=3` | 企业IT手册与历史案例混合检索（RRF/Rerank）及引用溯源；**禁止**访问MCP及创建/修改工单（`AgentRegistry`启动校验 `allowApprovalTools=false`） |
| **Diagnostic Agent** | `diagnostic_agent` | `mcp__*`, `request_user_input` | `maxRounds=6, maxCalls=10` | 查询模拟企业设备、办公网、VPN、DNS与历史故障，输出含现象、检查、证据、原因、建议、未决问题与是否人工介入的报告；明确标注 `SIMULATED_COMPANY`；**禁止**读写工单 |
| **Ticket Agent** | `ticket_agent` | `get_ticket`, `list_tickets`, `create_ticket`, `update_ticket`, `request_user_input` | `maxRounds=3, maxCalls=4` | 查询与维护工单，关联上游诊断/知识摘要；复用 `TicketTools`、事务审批、行锁及幂等机制，严格区分 `status=PENDING`（待处理）与审批态 `PENDING`（待确认），**绝不绕过人工审批** |

### 3. MultiAgentState 共享状态与多轮RAG引用合并

- **结构化状态（`MultiAgentState`）**：通过 `V7__multi_agent.sql` 在 `ai_agent_run.state_snapshot` 持久化完整任务快照，在 `ai_agent_event` 记录 `SUPERVISOR`、`AGENT`、`HANDOFF`、`TOOL`、`STATE` 轨迹，保存 `originalRequest`、`executionMode`、`currentAgent`、`currentGoal`、`completedTasks`、`pendingTasks`、`deviceInfo`、`ragEvidence`、`mcpResults`、`diagnosis`、`ticketInfo`、`approvalStatus`、`handoffs`、`supplementalInputs`、`dispatchCount`、`agentDispatchCounts`、`recentDispatchSignatures` 与 `failureKind`。智能体间通过结构化对象交接，而非仅拼接聊天记录。
- **多轮/多Agent RAG引用合并**：升级 `RagTraceStore.save(...)`，同一 `assistantId` 下发生多次知识库检索时按 `chunkId` 去重合并并重新编号 `S1..Sn`，保留各次检索 `query` 与排序策略（如 `RRF`），防止后续检索覆盖先前引用。

### 4. 超时分类治理、MCP第三步超时根因及执行控制

- **此前“MCP连续调用第三步超时”根因定位与修复**：检查旧版 Docker 运行日志确认，MCP 本机工具调用仅耗时 `1~50 ms`，真正抛错来源是 `ModelClient` 原先 `.timeout(Duration.ofSeconds(35))` 作用于 OkHttp 整次 `callTimeout`，当包含全部 13 个工具的多轮对话流式耗时超过 `35s` 时，触发 `OpenAIIoException: Stream failed -> java.io.InterruptedIOException: timeout`（`RealCall.timeoutExit`），且 `ModelClient.publicError` 此前未区分流式超时与网络不可达。此外，在 18573 真实 `Qwen/Qwen3.5-4B` 联调中进一步排查确认：`extraBody("enable_thinking": false)` 已由 Spring AI `OpenAiChatModel` 正确注入，但内部 JSON/ReAct 步原本透传全额 `4096 maxTokens` 且首个空白SSE分片即触发 `sawResponse=true` 阻塞单次重试，同时无参提示缺失曾导致小模型反复调用 `mcp__search_fault_history({})` 触发 `MAX_ROUNDS_EXCEEDED`。
- **分类超时治理（`TimeoutPolicy` + `FailureKind`）**：将连接/流读取/单次模型调用/MCP连接/MCP调用/普通工具/RAG工具/整体任务预算拆分为独立可配置环境变量，并按模型响应实测与端到端链路协调配置（主部署由 [docker-compose.yml](file:///c:/Users/Administrator/Desktop/ITPilot/docker-compose.yml) 与 Nginx `proxy_read_timeout 420s` 协同保障）：

| 参数 | 默认值 | 对应故障类型（`FailureKind`） | 用途 |
|---|---|---|---|
| `ITPILOT_MODEL_CONNECT_TIMEOUT_MS` | `10000` | `MODEL_CONNECT_TIMEOUT` | 模型TCP连接超时 |
| `ITPILOT_MODEL_READ_TIMEOUT_MS` | `60000` | `MODEL_STREAM_TIMEOUT` | 模型SSE单次读超时 |
| `ITPILOT_MODEL_CALL_TIMEOUT_MS` | `90000` | `MODEL_STREAM_TIMEOUT` | 单次模型请求总超时；内部调度上限 `512`/`1200` tokens 并仅在客户端已见输出后才禁止重试 |
| `ITPILOT_MCP_CONNECT_TIMEOUT_MS` | `1200` | `MCP_CONNECT_TIMEOUT` / `MCP_UNAVAILABLE` | MCP握手与连通超时 |
| `ITPILOT_MCP_CALL_TIMEOUT_MS` | `3500` | `MCP_CALL_TIMEOUT` | 单次MCP JSON-RPC调用超时 |
| `ITPILOT_TOOL_TIMEOUT_MS` | `5000` | `TOOL_TIMEOUT` | 单业务工具执行超时（Schema失败返回必需参数提示） |
| `ITPILOT_RAG_TOOL_TIMEOUT_MS` | `18000` | `TOOL_TIMEOUT` | RAG检索+Embedding/Rerank超时 |
| `ITPILOT_TASK_TIMEOUT_MS` | `420000` | `TASK_TIMEOUT` | 活跃执行总预算（严格扣除人工审批等待与等待用户输入挂起时间） |
| `ITPILOT_MULTI_AGENT_MAX_DISPATCHES` | `6` | `MAX_DISPATCHES_EXCEEDED` | Supervisor最大智能体调度次数 |
| `ITPILOT_MULTI_AGENT_MAX_ROUNDS` | `6` | `MAX_ROUNDS_EXCEEDED` | 单专业Agent内层ReAct最大轮次上限 |

- **执行控制与恢复**：支持循环/重复调度检测（`AGENT_LOOP_DETECTED`）、主动停止取消（`CANCELLED`）、缺少参数挂起补充信息（`WAITING_USER_INPUT`）、等待审批与拒绝处理（`WAITING_APPROVAL` / `CANCELLED`）、容器重启后从 PostgreSQL `state_snapshot` 恢复（`/api/chat/conversations/{id}/agents/{agentId}/resume`），以及通过事务行锁与幂等状态保证已确认的写工单操作绝不重复执行。

### 5. 前端多智能体可视化与工作模式

直接整合到 `http://127.0.0.1:18573/chat`，保留既有界面风格与 SSE 流式机制：

- **三种用户可选工作模式**（顶部 `工作模式` 下拉选择器）：
  1. `多智能体模式（Supervisor调度）`（默认 `MULTI_AGENT`）
  2. `单智能体模式（AgentExecutor基线）`（`SINGLE_AGENT`）
  3. `知识库问答模式（纯RAG检索）`（`KNOWLEDGE_RAG`，只读无写工具）
- **Multi-Agent 执行面板（`MultiAgentPanel.tsx`）**：实时展示执行模式、当前/已完成智能体序列、Supervisor调度决策与公开依据、智能体交接记录（`handoffs`）、MCP 诊断记录（含 `SIMULATED_COMPANY` 模拟企业数据标记）、RAG检索词/排序方式/引用片段芯片、工单与审批状态（严格区分 `待处理 (PENDING)` 与审批 `已执行`）、故障诊断结论、调度次数/决策轮数/工具调用次数/活跃耗时/实际Token、任务最终状态与失败分类，支持折叠展开完整执行链路、用户补充信息及审批后恢复，且屏蔽任何 `<think>` 隐藏推理。

### 6. Multi-Agent 综合验收结果

| 验证环境与范围 | 实测结果摘要 |
|---|---|
| **后端单元测试**（`.\dev.cmd package`） | **27/27 通过**（`Failures: 0, Errors: 0`），覆盖 `TimeoutGovernanceTest`、`AgentRegistryPermissionTest`、`MultiAgentGraphTest`、`ToolExecutorTest`、`ModelClientTest`、`ContextBudgetTest`、`TicketStatusTextTest`、`HealthControllerTest` |
| **隔离QA环境 — 全流程与重启恢复**（Postgres `28644` pgvector `0.8.2` + Flyway V1–V7 + Redis `28679` + 真实MCP `28682` + 后端 `28680`） | `verify-multiagent.mjs --fixture` 与重启后 `--inspect` 全通：覆盖场景1（纯KB返回30秒+引用）、场景2（纯查单 `PENDING=待处理`）、场景3（诊断+模拟标记）、场景4a/4b（拒绝建单0张；并发重复审批幂等仅建1张并禁止重放）、场景5（补充信息恢复、`AGENT_LOOP_DETECTED`、`MAX_ROUNDS_EXCEEDED`、主动停止 `CANCELLED`）、场景6（`TOOL_PERMISSION_DENIED` 权限隔离、`SINGLE_AGENT` 与 `KNOWLEDGE_RAG` 回归），以及重启后 `WAITING_APPROVAL` 审批恢复 |
| **隔离QA环境 — 分类超时与异常注入**（短超时实例 + 可控Mock MCP `28683` / Model `28681`） | `verify-multiagent.mjs --exceptions` **6/6 通过**：`MCP_CALL_TIMEOUT`、`MCP_UNAVAILABLE`、`MODEL_STREAM_TIMEOUT`、`TASK_TIMEOUT`、审批等待时间（`3.6s > 3.0s` 预算）不计入活跃超时、以及模型断连 `MODEL_UNAVAILABLE` |
| **18573 真实模型业务验收**（硅基流动 `Qwen/Qwen3.5-4B` + `BAAI/bge-m3` + `BAAI/bge-reranker-v2-m3` + 模拟企业MCP） | `verify-multiagent.mjs --live` **全通过（exit code 0）**：<br>• 场景1（会话73）：仅调度 `knowledge_agent`，命中 5 条片段（`RRF`），正确回答 `30秒` 并溯源 `vpn.md`（`79.6s`）<br>• 场景2（会话74）：仅调度 `ticket_agent`，准确返回 `IT-00007` 业务状态 **待处理（PENDING）**（`91.1s`）<br>• 场景3（会话75）：诊断 `DEV-0001` 执行 `get_device_info`、`check_network_status`、`check_vpn_status`，明确标注模拟数据，因检测到 `DEGRADED / INC-0101` Supervisor进一步调度 `ticket_agent` 提交待确认草案（审批前未入库）<br>• 场景4a拒绝（会话76）：人工拒绝后转为 `CANCELLED`，0张新工单<br>• 场景4b完整协作+审批恢复（会话77）：`diagnostic_agent`（5项模拟MCP全通过）→ `ticket_agent` 暂停待确认 → 人工确认仅创建高优先级工单 **`IT-00009`（PENDING）** → 任务恢复完成（`101.8s`，注：真实4B模型因诊断阶段已查得 `INC-0101` 与降级结论，Supervisor未额外再调度 `knowledge_agent`；三智能体串联链路已在隔离QA验证通过）<br>• 场景6回归（会话78/79）：`SINGLE_AGENT`（`8.9s`）与 `KNOWLEDGE_RAG`（5条片段）正常<br>• 容器重启验证：执行 `docker compose restart backend` 后重查会话 `73~79` 及 `IT-00009`，`stateSnapshot`、交接记录、工具检查点与业务工单状态完整保留；原有 `.env` SHA-256（`E6C34EE1...F5FD0B1A`）、8张既有工单、`IT-00007`、7份文档/42条向量及三模型配置完整无损 |
| **18573 真实浏览器UI验收**（`http://127.0.0.1:18573/chat`） | 验证 `工作模式` 下拉选择器（默认 `多智能体模式`）、会话 `77/74/73` Multi-Agent 面板所有展示字段、`待处理 (PENDING)` 与 `已执行` 标签、`SIMULATED_COMPANY` 模拟环境提示、RAG 引用芯片、耗时/实际Token、多处可展开执行链路（如会话77 20条链路记录），零 `<think>` 泄漏，控制台与HTTP错误均为 0 |

### 7. 三方案对比实验（Fixed Workflow vs Single Agent vs Multi-Agent）

使用统一脚本 `scripts/benchmark-multiagent.mjs` 在完全相同的7类业务任务集（简单知识问答、单工单查询、多条件工单查询、多工具故障诊断、跨智能体复杂任务、人工审批与任务恢复、异常/不存在工单处理）与相同配置/预算下实测对比三种编排方式，并将**模型服务端返回实际Token**与**本地Context估算Token/工具Schema估算Token**分开统计：

#### (A) 隔离脚本模型基准测试（消除外部API延迟波动与4B推理随机性，聚焦架构开销与路由差异）

| 方案 | 任务完成率 | 工具准确率 | 路由准确率 | 平均耗时 (ms) | P50 / P95 (ms) | 实际Prompt/Completion Token | 估算输入 / Schema Token | 平均模型调用次数 | 无效调用 / 超时率 / 审批成功 |
|---|---|---|---|---|---|---|---|---|---|
| `FIXED_WORKFLOW` | **100.0%** | **100.0%** | 39.3% | 110 | 87 / 259 | 4,100 / 255 | 8,103 / 2,383 | 6.00 | 0 / 0.0% / 100.0% |
| `SINGLE_AGENT` | **100.0%** | **100.0%** | — | **23** | **19 / 39** | **1,221 / 89** | **5,024 / 2,904** | **2.14** | 0 / 0.0% / 100.0% |
| `MULTI_AGENT` | **100.0%** | **100.0%** | **100.0%** | 51 | 39 / 99 | 3,732 / 271 | 7,040 / **1,369** | 5.43 | 0 / 0.0% / 100.0% |

#### (B) 18573 真实模型对比实验（硅基流动 `Qwen/Qwen3.5-4B` 同模型同预算实测）

| 方案 | 任务完成率 | 工具准确率 | 路由准确率 | 平均耗时 (ms) | P50 / P95 (ms) | 实际Prompt/Completion Token | 估算输入 / Schema Token | 平均模型调用次数 | 无效调用 / 超时率 / 审批成功 |
|---|---|---|---|---|---|---|---|---|---|
| `FIXED_WORKFLOW` | 42.9% | 66.7% | 11.9% | 210,906 | 175,531 / 420,007 | 7,870 / 1,278 | 7,655 / 2,272 | 5.00 | 2 / 42.9% / 0.0% |
| `SINGLE_AGENT` | **85.7%** | **85.7%** | — | **37,944** | **16,408 / 180,575** | **4,655 / 259** | **4,770 / 2,672** | **2.14** | **0** / 14.3% / **100.0%** |
| `MULTI_AGENT` | 71.4% | **85.7%** | **71.4%** | 77,736 | 53,866 / 178,225 | 8,209 / 966 | 8,335 / **2,247** | 5.43 | 2 / **0.0%** / 0.0% |

#### 客观分析与实验结论

1. **工具Schema精简与权限隔离优势明显**：在确定性基线中，`MULTI_AGENT` 将单次决策暴露的平均工具 Schema Token 从 `SINGLE_AGENT` 的 `2,904` 降至 `1,369`（降幅 **52.9%**），知识库问答与查单仅加载1~5个工具，从架构上杜绝了知识库专家越权建单或诊断专家直接篡改工单的风险；同时 `MULTI_AGENT` 在真实长链路基准中成为唯一保持 **0.0% 超时率** 的方案（`FIXED_WORKFLOW` 超时率 `42.9%`，`SINGLE_AGENT` 在 `cross_agent_complex` 出现 1 次 `180.6s` 超时）。
2. **动态调度显著优于固定Pipeline**：`FIXED_WORKFLOW` 对简单知识问答和单工单查询也强行串联多个节点，导致真实环境平均耗时高达 `210.9s`、完成率仅 `42.9%`、路由准确率仅 `11.9%`；Supervisor 动态路由仅在必要时调度对应专业智能体，真实平均耗时降至 `77.7s`，完成率提升至 `71.4%`。
3. **客观存在的调度开销与4B小模型边界**：在简单任务（单查工单、纯问答）中，`SINGLE_AGENT` 平均只需 `2.14` 次模型调用、`37.9s`、`4,655` 实际 Prompt Token；而 `MULTI_AGENT` 因外层 Supervisor 的路由决策与结果汇总，真实平均调用升至 `5.43` 次、耗时 `77.7s`（约为 `SINGLE_AGENT` 的 `2.05` 倍）、实际 Prompt Token `8,209`。同时，当 4B 级小模型自主接力多智能体复杂排查（如基准会话 98、99 中 `DiagnosticAgent` 因 Supervisor 目标包含历史故障而尝试 `mcp__search_fault_history({})` 或连续扩展5次MCP工具调用）时，受单智能体轮次保护限制出现 `MAX_ROUNDS_EXCEEDED`（完整跨智能体联调 `verify-multiagent.mjs --live` 会话 77 成功完成）。结论：**简单/低延迟场景可直接使用单智能体或快速知识库模式；复杂跨领域诊断、强权限隔离及可观测人工确认链路适合多智能体协同，配合更大参数模型或进一步精简 Supervisor fast-path 可继续压低路由耗时**。

### 8. 可复现验证与部署命令

```powershell
# 1. 编译后端单元测试 (27/27) 与打包 JAR
.\dev.cmd package "-Ditpilot.jar.name=itpilot-backend-multiagent"

# 2. 部署 Multi-Agent 后端与前端至 18573（保留既有数据库与 .env）
Copy-Item -Force itpilot-backend\target\itpilot-backend-multiagent.jar .tools\docker-rag\backend\itpilot.jar
docker compose -f docker-compose.yml -f .tools/docker-rag/compose.yml up -d --build --no-deps --wait --wait-timeout 180 backend frontend

# 3. 18573 真实模型全业务场景验收与三方案对比基准
node scripts/verify-multiagent.mjs --live http://127.0.0.1:18573/api
node scripts/benchmark-multiagent.mjs --live http://127.0.0.1:18573/api bench-live.json

# 4. 隔离环境全流程 / 重启恢复 / 分类超时与异常 / 确定性对比基准
node scripts/verify-multiagent.mjs --fixture http://127.0.0.1:28680/api ma-receipt.json
node scripts/verify-multiagent.mjs --inspect http://127.0.0.1:28680/api ma-receipt.json
node scripts/verify-multiagent.mjs --exceptions http://127.0.0.1:28680/api 28683 28681
node scripts/benchmark-multiagent.mjs --fixture http://127.0.0.1:28680/api bench-fixture.json
```

## 模型治理、智能路由与Agent性能优化

在 Multi-Agent、RAG 与 MCP 架构之上，继续完成多智能体已知缺陷修复、低成本智能任务路由、AES-GCM 加密多模型治理、按任务角色路由、Resilience4j 熔断降级重试、Agent 执行性能优化与全链路可观测升级，并完整整合进 `18573` 现有工作台的 `/chat` 与 `/settings/model`。本阶段未引入 RocketMQ、完整用户认证或公网云部署，相关扩展边界保留为后续工程演进项。

### 1. Multi-Agent 已知问题根因与修复

| 缺陷现象 | 根因定位 | 工程修复与回归验证 |
|---|---|---|
| **基准会话 98 / 99 `MAX_ROUNDS_EXCEEDED`** | `DiagnosticAgent` 默认暴露全部 7 个 `mcp__*` 工具，4B 小模型在已获取设备与 VPN 状态后仍连续扩调无关工具或空参调用 `mcp__search_fault_history({})`，消耗完 `maxRounds=6` | 1. 引入 `TaskRequirements` + 任务级工具裁剪，未明确涉及历史故障/DNS/用户设备列表/通用服务目录时不加载对应 Schema<br>2. `AgentExecutor` 增加无进展收敛 guard：已有有效工具观测后若连续 `2` 轮无新成功执行，禁用工具列表并提示模型直接基于现有证据收敛（仅出现纯失败循环且无有效数据时仍保留 `MAX_ROUNDS_EXCEEDED` 保护） |
| **协作会话 77 跳过用户明确要求的操作手册** | 真实 4B `SupervisorAgent` 在 `diagnostic_agent` 检出 `VPN DEGRADED / INC-0101` 后直接跳转 `ticket_agent` 或 `synthesize`，遗漏了用户原话要求查阅的“公司处理手册” | 1. `TaskRequirements.analyze(...)` 确定性提取必需专业 Agent 清单（`diagnostic_agent` / `knowledge_agent` / `ticket_agent`）<br>2. `SupervisorAgent.decide(...)` 通过 `TaskRequirements.missingRequiredAgents(state)` 强制校验：在必需专家（如 `knowledge_agent`）未完成前拦截 `ticket_agent` 与 `synthesize` 跳转，并更新验收判据引入 `requirementFulfillmentRate`（需求完整满足率，遗漏必查手册不得判全通） |
| **基准审批成功率 `0%` 归因模糊** | 旧版基准仅统计布尔 `approvalOk`，将「执行前已失败（如会话 99）」与「进入了审批但审批执行失败」「用户主动拒绝」混为一谈 | `benchmark-multiagent.mjs` 改为细粒度 `approvalOutcome` 枚举区分 `APPROVED_COMPLETED`、`USER_REJECTED`、`NOT_ENTERED_TASK_FAILED`、`NOT_ENTERED_NO_PROPOSAL`、`APPROVAL_EXECUTION_FAILED`，并新增「全链路诊断+手册+建单」与「人工审批拒绝控制」用例 |

### 2. 智能任务路由（`TaskRouter`）

通过 [TaskRouter.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/multiagent/TaskRouter.java) 与 [ExecutionMode.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/multiagent/ExecutionMode.java) 统一对外提供 4 种工作模式（默认 `AUTO`），同时在后端保留 `DIRECT_CHAT` 与对比基线 `FIXED_WORKFLOW`：

| 入口与路由路径 | 适用任务场景 | 路由判定与执行成本 |
|---|---|---|
| **Rule 0：延续锁（Continuation Lock）** | `WAITING_USER_INPUT`（待补充信息）与 `WAITING_APPROVAL`（待审批恢复）会话 | 优先锁定活跃任务的原 `executionMode`（`CONTINUATION`），确保恢复或审批期间绝不切换模式或丢失状态 |
| **Rule 1 → `MULTI_AGENT`** | 需要跨领域专家协同（如诊断 + 手册 + 建单）或涉及 2 个及以上故障域且 MCP 可用 | 规则零开销直接命中 `SupervisorAgent` 状态图；仅加载必要专业链路 |
| **Rule 2/3/4 → `SINGLE_AGENT`** | 单一工单查询/列表（`SIMPLE_TICKET`）、单领域建单/更新（`TICKET_ACTION`）或单点设备/网络检查（`SINGLE_DIAGNOSIS`） | 规则命中直接走 `AgentExecutor`，并由 `routeDecision.scopedTools()` 仅注入该子类最小工具白名单（如查单仅 `get_ticket`, `list_tickets`） |
| **Rule 5 → `KNOWLEDGE_RAG`** | 企业 IT 手册/规章/验证码有效期等纯知识问答 | 规则零大模型调用直连 `RagPipeline`，无工具 Schema 与 ReAct 循环开销 |
| **Rule 6 → `DIRECT_CHAT`** | 普通闲聊、打招呼或非企业私域基础问答 | 零工具、零 RAG、零 Supervisor 直答 |
| **Rule 7 → `INTENT_ROUTING` / 安全默认** | 仅对前序规则未覆盖的模糊输入触发 | 可选调用轻量 `INTENT_ROUTING` 分类器返回严格 JSON；不可用或异常时降级至安全规则默认，完整记录 `requestedMode`、`executionMode`、`routeReason`、`routeElapsedMs` |

### 3. 多模型治理与按任务角色路由（`ChatModelRegistry` + `ModelRouter`）

- **AES-256-GCM 加密多模型池（`ai_chat_model`）**：Flyway `V8__model_governance_routing.sql` 从既有 `ai_model_settings (id=1)` 无损迁移 `default-chat`（保留原 `Qwen/Qwen3.5-4B`、`https://api.siliconflow.cn/v1` 与 `streamUsage=false`），同时完全保留既有 `rag_model_settings` 中的 `BAAI/bge-m3` 与 `BAAI/bge-reranker-v2-m3`。新增模型通过 [ChatModelRegistry.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/model/ChatModelRegistry.java) 复用 `ModelKeyCipher` 加密密钥存储，支持供应商/Base URL/Temperature/Max Tokens/`contextWindow`/Function Calling/SSE/结构化输出能力标记、优先级、启用开关、独立连通测试（`POST /api/ai/models/{id}/test`），并与旧版 `/api/ai/model` 保持双向同步，API 与前端均不回显明文密钥。
- **8 类任务角色路由（`ModelRouter` + `ModelTaskRole`）**：预置 `DIRECT_CHAT`、`INTENT_ROUTING`、`SUPERVISOR`、`KNOWLEDGE_AGENT`、`DIAGNOSTIC_AGENT`、`TICKET_AGENT`、`HISTORY_SUMMARY`、`FINAL_SYNTHESIS` 八类角色，[ModelRouter.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/model/ModelRouter.java) 按「主模型规则 → 备用模型规则 → 同能力高优先级启用模型」排序，校验 `supportsFunctionCalling`/`supportsSse`/`supportsStructuredOutput` 兼容性，并将非 `OPEN` 状态健康模型排在熔断 `OPEN` 模型之前；当仅配置单个默认模型时透明退化为单模型模式。

### 4. 熔断、重试、降级与 SSE 安全性（Resilience4j `2.4.0`）

- **真实状态机与版本兼容**：在 `itpilot-backend/pom.xml` 仅引入 `io.github.resilience4j:resilience4j-circuitbreaker:2.4.0`（零依赖冲突，不升级 Spring Boot `4.2.0`、Spring AI `2.1.0`、Spring AI Alibaba `2.1.0.1`），由 [ModelResilienceService.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/model/ModelResilienceService.java) 管理每个 `modelId` 独立的 `CircuitBreakerRegistry`（`CLOSED -> OPEN -> HALF_OPEN -> CLOSED` 自动探测恢复，支持手动 `POST /api/ai/models/{id}/reset-circuit`）。
- **分类失败与有限退避**：[ModelClient.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/model/ModelClient.java) 与 [FailureKind.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/agent/FailureKind.java) 明确区分 `MODEL_RATE_LIMITED (429)`、`MODEL_SERVICE_ERROR (5xx)`、`MODEL_CIRCUIT_OPEN`、`MODEL_CONNECT_TIMEOUT`、`MODEL_STREAM_TIMEOUT`、`MODEL_UNAVAILABLE`；可重试瞬态故障在剩余预算内执行有限次指数退避重试，耗时仍不足或连续失败触发熔断后切换至下一个兼容备用模型。
- **零重复与防旁路护栏**：[ChatGeneration.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/chat/ChatGeneration.java) 在 `requestWithResilience(...)` 中维护 `sawClientOutput`——**一旦向客户端发出任何可见 SSE 文本分片，后续断流禁止重试与切模型**，杜绝同一回答半截切换导致的重复文本拼接；审批后恢复期间即使发生模型降级切换，也严格复用既有的数据库工单状态、事务行锁与幂等键，**绝不重复创建工单或绕过人工确认**。

### 5. Agent 执行性能优化与全链路可观测

- **任务级工具裁剪与并行只读执行**：`DiagnosticAgent` 与 `TicketAgent`（及 `AUTO -> SINGLE_AGENT` 路由）仅注入当前任务实际所需的工具 Schema；[AgentExecutor.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/agent/AgentExecutor.java) 通过内置虚拟线程池（`Executors.newVirtualThreadPerTaskExecutor()`）识别同轮连续独立的只读工具（`Kind.READ` 且工具名不重复）并行执行并按原始 `ToolCall` 顺序回填观察结果，涉及 `APPROVAL` / `USER_INPUT` 或写操作始终保持严格串行。
- **0-LLM Fast-Path 与动态窗口预算**：[MultiAgentGraph.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/multiagent/MultiAgentGraph.java) 在 `supervisorNode(...)` 中对「审批刚执行完毕且无其余必需任务」或「单专家任务已完成且标记 `useLastAgentAnswer`」两条路径跳过多余一次 Supervisor 模型往返直接汇聚；[ContextManager.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/memory/ContextManager.java) 与 `ContextBudget` 根据实际选中模型的 `contextWindow` 动态预算历史与紧凑化工具观察。
- **严格区分真实与估算指标（`ai_model_call_log`）**：每次模型尝试记录 `trace_id`、`conversation_id`、`message_id`、`agent_run_id`、`execution_mode`、`agent_name`、`task_role`、`model_id`、`provider`、`status`、`failure_kind`、`http_status`、`latency_ms`、`first_token_ms`、真实 Token（`actual_prompt_tokens` / `actual_completion_tokens` / `actual_total_tokens`，未启或未返回用量时**严格保持 `null` 不填 `0`**）、本地估算输入 Token（`estimated_input_tokens`）、`retry_attempt`、`is_fallback`、`fallback_from_model_id` 与 `circuit_state`；前端在 [Chat.tsx](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-frontend/src/pages/Chat.tsx)、[MultiAgentPanel.tsx](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-frontend/src/components/MultiAgentPanel.tsx) 与 [ModelSettings.tsx](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-frontend/src/pages/ModelSettings.tsx) 直观展示（继续屏蔽任何 `<think>` 隐藏内容与明文密钥，Embedding 与 Rerank 标签页保持不变）。

### 6. 模型治理与智能路由综合验收（严格区分隔离测试与 18573 实测）

| 验证环境与项目 | 实测结果摘要 |
|---|---|
| **后端单元测试**（`.\dev.cmd package`） | **40/40 通过**（`Failures: 0, Errors: 0`）：在既有 `27` 项基础上新增 `TaskRouterTest`（6 项：延续锁/规则路由/模糊意图分类）、`ModelRouterResilienceTest`（4 项：角色/能力匹配/熔断排序/AES-GCM 密文隔离与零明文输出）、`AgentOptimizationTest`（3 项：必需专家防跳过/只读并发工具顺序/无进展收敛） |
| **隔离 QA 环境 — 全链路与模型治理验证**（Postgres `28644` + Flyway V1–V8 + Redis `28679` + 真实 MCP `28682` + 本地 Mock 模型） | `verify-multiagent.mjs`（场景 1–6、`--inspect` 重启恢复、`--exceptions` 6/6 超时与异常注入）全部通过；`verify-governance.mjs --fixture` **全项通过**：<br>• `Gov-14`：多模型 CRUD 与 PostgreSQL 密文校验通过，API 与 DB 均零 `sk-*` 明文<br>• `Gov-1`：`AUTO -> KNOWLEDGE_RAG` 命中 `vpn.md` 答出 `30 秒`，`streamUsage=false` 时实际 Token 严格为 `null`<br>• `Gov-2`：`AUTO -> SINGLE_AGENT` 低成本查单（`待处理/PENDING`）<br>• `Gov-3/5`：`AUTO -> MULTI_AGENT` 强制执行全部 3 个专业智能体（`diagnostic_agent -> knowledge_agent -> ticket_agent`）<br>• `Gov-12/13`：审批提交后主模型返回 HTTP `503` 自动降级至备用模型完成恢复，工单总数严格仅 `+1`（`create_ticket` 仅 1 条）<br>• `Gov-7a`：模拟 HTTP `429` 触发指数退避重试后在主模型恢复成功<br>• `Gov-7b/8/9`：模拟连续 HTTP `502` 触发 Resilience4j `CLOSED -> OPEN` 短路拦断、启用备用期间绕过故障主模型成功响应、等待开路窗口后经 `HALF_OPEN` 探针自动恢复至 `CLOSED`<br>• `Gov-11`：SSE 输出部分文本后断流不触发重试或模型切换，可见正文仅出现一次<br>• `Gov-10`：删除备用模型后单模型模式正常完成任务 |
| **18573 真实环境 — 已完成项目与容器重启持久性**（2026-12-09 部署后实测） | • Flyway `V8` 平滑迁移：`ai_chat_model (default-chat)` 与原 `ai_model_settings (id=1)` 的 Base URL、模型名、流式用量标志及 AES-GCM 密文逐字节一致<br>• 执行 `docker compose restart backend` 后就绪接口 `/api/health/readiness` 返回 `{postgres:true, redis:true, pgvector:true}`；`GET /api/ai/models`、`GET /api/ai/models/routing`（8 角色）、`GET /api/ai/models/observability` 与 `GET /api/mcp`（`CONNECTED`，7 个只读工具）均正常<br>• SiliconFlow 真实 Embedding（`BAAI/bge-m3`，1024 维，`1857ms`）与 Rerank（`BAAI/bge-reranker-v2-m3`，`531ms`）连通测试通过，知识库混合检索可用<br>• **真实观测遥测验证（会话 101）**：实测 `AUTO -> DIRECT_CHAT` 触发硅基流动上游超时时，后端准确记录 3 条 `ai_model_call_log`（`latency_ms=90068 / 90004 / 90005`、`retry_attempt=0 / 1 / 2`、`circuit_state=CLOSED -> CLOSED -> OPEN`、`actualTotalTokens=null`、`estimatedInputTokens=537`）并完成持久化<br>• **数据零破坏**：既有 `.env` SHA-256（`E6C34EE16B8BF94C0B09681D6CC6E772390DC348DD285165BB005644F5FD0B1A`）、10 张工单（含 `IT-00007`、`IT-00009`）、1 个知识库 / 7 份文档 / 42 个向量分块、双 RAG 模型及既有历史会话（含会话 `73, 74, 77, 98, 99, 100`）全部完好 |
| **18573 真实浏览器 UI 验收**（`http://127.0.0.1:18573/`） | 实测 `/chat` 与 `/settings/model`：<br>• `/chat` 工作模式选择器完整渲染 4 种模式且默认选中 `自动模式（智能路由）`；回查会话 `77`（Multi-Agent 面板、调度 2 次、交接记录、20 条可展开执行链路、`SIMULATED_COMPANY` 模拟标记、`待处理 (PENDING)` 与 `已执行` 标签）、会话 `73`（`vpn.md` 与 `S1..S5` 引用芯片）及会话 `101`（`DIRECT_CHAT` 路由依据、`Trace acf33822`、重试与超时详情）均正常<br>• `/settings/model` 展示治理 KPI 汇总卡、模型池状态/能力徽章/优先级、“新增Chat模型”弹窗（打开并取消保存）、8 角色路由表、历史调用与失败明细表，以及原封不动的 `Embedding`（`BAAI/bge-m3`）与 `Rerank`（`BAAI/bge-reranker-v2-m3`）配置页<br>• 全程浏览器控制台错误 `0`、非预期 HTTP 4xx/5xx `0`、`<think>` 泄漏 `0`、明文 Key 泄漏 `0` |
| **18573 真实 Chat 上游实测现状（诚实阻塞说明）** | 2026-12-09 00:26–00:42 验收窗口内，同网络下同供应商的 SiliconFlow Embedding 与 Rerank 接口均在 2 秒内正常响应，但 18573 既有的对话接口 `https://api.siliconflow.cn/v1/chat/completions`（`Qwen/Qwen3.5-4B`）连续出现 90 秒无响应头上游超时（HTTP 502 / `MODEL_STREAM_TIMEOUT`：会话 `101` 耗时 `271,674ms` 三次尝试均在 90s 超时，两次独立连接测试 `POST /api/ai/models/default-chat/test` 在重置熔断间隔 30s 后仍于 `90,013ms` 与 `90,045ms` 返回 502）。遵循绝不创建付费资源及绝不伪造实时数据的原则，18573 真实模型的三智能体完整协作复测、四方案实时对比基准与 3 次延迟波动测试暂未在拥塞窗口强行写入，待 `Qwen/Qwen3.5-4B` 上游恢复或由操作者在 `18573` 配置可用模型后可直接运行下文复现命令补测。 |

### 7. 优化前后四方案对比实验（Fixed Workflow vs Single Agent vs Multi-Agent vs AUTO）

#### (A) 隔离脚本模型对比：既有 7 题基准（优化前后）与 10 题扩展四方案实测

确定性 Mock 模型隔离环境消除外部 API 队列抖动，用于精确度量架构级路由效率、工具 Schema 裁剪、Fast-Path 收益及审批状态拆分：

| 评测范围 | 方案 | 任务完成率 | 需求完整满足率 | 工具准确率 | 路由准确率 | 平均耗时 / P50 / P95 (ms) | 首Token (ms) | 实际 Prompt / Comp Token | 估算输入 / Schema Token | 平均模型调用 | 无效调用 / 超时 / 审批 |
|---|---|---:|---:|---:|---:|---|---:|---|---|---:|---|
| 7题基线(优化前) | `MULTI_AGENT` | 100.0% | — | 100.0% | 100.0% | 51 / 39 / 99 | — | 3,732 / 271 | 7,040 / 1,369 | 5.43 | 0 / 0.0% / 100.0% |
| 7题基线(优化后) | `FIXED_WORKFLOW` | **100.0%** | **100.0%** | **100.0%** | 39.3% | 111 / 90 / 253 | 11 | 3,902 / 257 | 7,921 / 2,383 | 6.00 | 0 / 0.0% / 100.0% |
| 7题基线(优化后) | `SINGLE_AGENT` | **100.0%** | **100.0%** | **100.0%** | — | **23 / 22 / 35** | **2** | **1,299 / 100** | 5,090 / 2,904 | **2.14** | 0 / 0.0% / 100.0% |
| 7题基线(优化后) | `MULTI_AGENT` | **100.0%** | **100.0%** | **100.0%** | **100.0%** | 48 / 37 / 93 | **1** | 2,844 / 223 | 4,878 / 574 | 4.57 | 0 / 0.0% / 100.0% |
| 7题基线(优化后) | **`AUTO`（默认）** | **100.0%** | **100.0%** | **100.0%** | **100.0%** | 37 / 26 / 99 | 3 | 2,485 / 179 | **4,379 / 539** | 3.86 | 0 / 0.0% / 100.0% |
| 10题扩展(优化后) | `FIXED_WORKFLOW` | **100.0%** | **100.0%** | **100.0%** | 42.5% | 100 / 79 / 253 | 8 | 3,732 / 256 | 7,604 / 2,286 | 5.80 | 0 / 0.0% / 100.0% |
| 10题扩展(优化后) | `SINGLE_AGENT` | **100.0%** | **100.0%** | **100.0%** | — | **22 / 19 / 35** | 3 | **1,232 / 100** | 4,785 / 2,710 | **2.00** | 0 / 0.0% / 100.0% |
| 10题扩展(优化后) | `MULTI_AGENT` | **100.0%** | **100.0%** | **100.0%** | **100.0%** | 47 / 36 / 93 | **1** | 2,824 / 223 | 4,917 / 605 | 4.50 | 0 / 0.0% / 100.0% |
| 10题扩展(优化后) | **`AUTO`（默认）** | **100.0%** | **100.0%** | **100.0%** | **100.0%** | 36 / 20 / 99 | 3 | 2,447 / 178 | **4,357 / 581** | 3.80 | 0 / 0.0% / **100.0%** |

> 10 题扩展套件包含普通闲聊、简单知识问答、单/多条件工单查询、多工具诊断、跨智能体排查、完整诊断+手册+高优建单（审批后恢复）、工单拒绝控制及不存在工单异常；审批细分统计 `APPROVED_COMPLETED=2, USER_REJECTED=1`。

#### (B) 18573 真实模型历史对比基线（优化前，2026-12-08 实测留档）

| 方案（优化前真实 `Qwen/Qwen3.5-4B`） | 任务完成率 | 工具准确率 | 路由准确率 | 平均耗时 / P50 / P95 (ms) | 实际 Prompt / Comp Token | 估算输入 / Schema Token | 平均模型调用 | 无效调用 / 超时率 / 审批成功 |
|---|---:|---:|---:|---|---|---|---:|---|
| `FIXED_WORKFLOW` | 42.9% | 66.7% | 11.9% | 210,906 / 175,531 / 420,007 | 7,870 / 1,278 | 7,655 / 2,272 | 5.00 | 2 / 42.9% / 0.0% |
| `SINGLE_AGENT` | **85.7%** | **85.7%** | — | **37,944 / 16,408 / 180,575** | **4,655 / 259** | **4,770 / 2,672** | **2.14** | **0** / 14.3% / **100.0%** |
| `MULTI_AGENT` | 71.4% | **85.7%** | **71.4%** | 77,736 / 53,866 / 178,225 | 8,209 / 966 | 8,335 / **2,247** | 5.43 | 2 / **0.0%** / 0.0% |

#### 实验定量收益分析

1. **工具 Schema 与上下文精简**：在同题 7 题隔离对照中，优化后的 `MULTI_AGENT` 平均工具 Schema Token 从 `1,369` 降至 `574`（**降幅 58.1%**），估算总输入 Token 从 `7,040` 降至 `4,878`（**降幅 30.7%**），平均模型调用次数从 `5.43` 降至 `4.57`（**降幅 15.8%**）。
2. **`AUTO` 智能路由综合最优**：默认 `AUTO` 模式将普通问答直连 `DIRECT_CHAT`、手册问答直连 `KNOWLEDGE_RAG`、单领域工单与异常查询下沉 `SINGLE_AGENT`、跨领域排查交由 `MULTI_AGENT`，在 7 题隔离基准下取得 **100% 完成率 / 100% 需求满足率 / 100% 路由准确率**，工具 Schema Token 仅 `539`（较 `SINGLE_AGENT` 的 `2,904` **降低 81.4%**），10 题扩展套件下平均仅 `36ms`（P50 `20ms`）与 `3.80` 次调用。
3. **18573 真实环境对比说明**：本次发布时因 `api.siliconflow.cn` 上游 `Qwen/Qwen3.5-4B` 对话接口处于 90s 超时拥塞窗口，未补跑新版四方案真实对比表与 3 次真实波动表；上表 (B) 严格保留优化前真实基线供历史参照。

### 8. 核心类、数据表、接口、复现命令与已知局限

| 模块 | 新增 / 升级核心类与产物 | 核心职责 |
|---|---|---|
| **路由与任务分析** | [TaskRouter.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/multiagent/TaskRouter.java)、[TaskRequirements.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/multiagent/TaskRequirements.java)、[ExecutionMode.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/multiagent/ExecutionMode.java) | 4 模式智能路由、延续锁、必需专家抽取与子任务防跳过约束 |
| **多模型治理与熔断** | [ChatModelRegistry.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/model/ChatModelRegistry.java)、[ModelRouter.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/model/ModelRouter.java)、[ModelResilienceService.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/model/ModelResilienceService.java)、[ModelGovernanceController.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/model/ModelGovernanceController.java)、[ModelTaskRole.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/model/ModelTaskRole.java) | AES-GCM 多模型池、8 角色路由、Resilience4j 熔断状态机与调用日志统计 |
| **执行优化与流控** | [AgentExecutor.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/agent/AgentExecutor.java)、[SupervisorAgent.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/multiagent/SupervisorAgent.java)、[DiagnosticAgent.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/multiagent/DiagnosticAgent.java)、[TicketAgent.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/multiagent/TicketAgent.java)、[MultiAgentGraph.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/multiagent/MultiAgentGraph.java)、[ChatGeneration.java](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/java/com/itpilot/chat/ChatGeneration.java) | 虚拟线程只读工具并行、无进展收敛、0-LLM Fast-Path、SSE 输出防重、审批恢复安全切模 |
| **持久化迁移（`V8`）** | [V8__model_governance_routing.sql](file:///c:/Users/Administrator/Desktop/ITPilot/itpilot-backend/src/main/resources/db/migration/V8__model_governance_routing.sql) | 新增 `ai_chat_model`、`ai_model_routing_rule`、`ai_model_call_log` 并扩展 `ai_agent_run` / `ai_agent_event` |
| **新增治理 REST API** | `/api/ai/models`、`POST /api/ai/models`、`PUT/DELETE /api/ai/models/{id}`、`POST /api/ai/models/{id}/test`、`POST /api/ai/models/{id}/reset-circuit`、`GET/PUT /api/ai/models/routing`、`GET /api/ai/models/observability` | 完整提供 Chat 多模型治理、角色路由配置、熔断复位及实时观测聚合查询 |

```powershell
# 1. 后端 40 项单元测试与构建 JAR
.\dev.cmd package "-Ditpilot.jar.name=itpilot-backend-v3"

# 2. 更新 18573 工作台（保留现有卷、数据库与 .env）
Copy-Item -Force itpilot-backend\target\itpilot-backend-v3.jar .tools\docker-rag\backend\itpilot.jar
docker compose -f docker-compose.yml -f .tools/docker-rag/compose.yml up -d --build --no-deps --wait --wait-timeout 180 backend frontend

# 3. 隔离环境全套模型治理、Resilience4j熔断及确定性四方案基准
node scripts/verify-governance.mjs --fixture http://127.0.0.1:28680/api 28644
node scripts/benchmark-multiagent.mjs --fixture http://127.0.0.1:28680/api bench-v3-fixture.json

# 4. 18573 只读实测。换用新的输出文件名，冒烟全部通过后才运行两轮四方案对比
node scripts/benchmark-multiagent.mjs --smoke http://127.0.0.1:18573/api bench-35b-smoke-new.json
node scripts/benchmark-multiagent.mjs --live http://127.0.0.1:18573/api bench-35b-comparison-new.json 2 bench-35b-smoke-new.json
```

**已知局限**：
1. **外部轻量模型稳定度边界**：`Qwen/Qwen3.5-4B` 在免费或共享上游并发较高时存在显著长尾延迟与 90s 超时波动，生产使用时建议在 `/settings/model` 配置多供应商备用模型并按角色将 `SUPERVISOR` 分配给结构化能力更稳定的模型。
2. **单模型降级能力边界**：仅配置单个启用 Chat 模型时，Resilience4j 可拦截雪崩并发并返回清晰熔断错误（`MODEL_CIRCUIT_OPEN`），但需要管理员配置至少一个备用兼容模型后才能自动跨模型接管。
3. **当前演示权限边界**：继续沿用本地单租户演示用户与容器内网 MCP 隔离边界，多租户鉴权、用户隔离及分布式任务队列（如 RocketMQ）留待下一阶段实现。

### 2026-12-09 主备路由复验与真实实验隔离

- 18573的主模型为`Qwen/Qwen3.5-35B-A3B`，连接测试HTTP 200。备用记录曾把API地址填入Model ID，8条路由的备用字段均为空。已修正为`Qwen/Qwen3.5-4B`，并核对8条路由均使用`default-chat → backup-qwen`。备用模型出现在其现有密钥可见的模型目录中。本轮应用连接测试得到HTTP 502超时，独立非流式和SSE测试均未在40秒内完成。
- 历史会话119的主模型当时是4B。调用日志84～86显示三次约90秒的流式超时，随后会话120～151产生32条零时延的`MODEL_CIRCUIT_OPEN`记录。这些请求由本地熔断器直接拦截。当时模型级熔断器由所有实验方案共用，旧脚本在约5.5秒内继续提交了后续任务，短于默认30秒开路等待窗口，且没有可用备用路由。
- 新实验在每个方案和每轮重复开始时检查两个熔断器。检测到OPEN或HALF_OPEN就停止，交由既有恢复机制处理。两者CLOSED时复位统计窗口并记录前后状态，避免前一方案改变下一方案的起始窗口。连续两次上游失败时停止后续请求。单个用例内也监控已记录的连续上游失败，并取消仍在运行的请求。
- 正式比较使用相同的只读手册、工单查询和跨专家诊断题，依次测试`FIXED_WORKFLOW`、`SINGLE_AGENT`、`MULTI_AGENT`、`AUTO`。第二轮倒序。实际使用备用模型的案例与日志窗口不完整的案例保留明细，并从35B单模型汇总中排除。新报告每项落盘，文件已存在时停止。历史`bench-v3-live.json`与`bench-v3-variance.json`保留。
- Token来自提供商逐调用返回的用量日志。35B按对应输入档位计费，输入低于128k时每百万输入/输出Token分别为¥0.40/¥3.20，4B按公开免费价计。报告将未提供用量的调用标为缺失，金额为可观测聊天调用的估算，Embedding、Rerank、代金券和账单结算单独核对。[35B定价](https://www.siliconflow.cn/models/Qwen%2FQwen3.5-35B-A3B) · [4B定价](https://www.siliconflow.cn/models/Qwen%2FQwen3.5-4B)
- 本次在独立PostgreSQL、Redis和MCP中重新运行治理验收。注入持续HTTP 503验证审批后自动切备用与唯一工单写入，注入HTTP 502验证CLOSED、OPEN、不发上游请求、备用接管、HALF_OPEN、回到CLOSED。429重试及SSE已输出时不重复生成也通过。正式站点使用只读实验。
- 实验脚本的本地模拟接口回归覆盖8个隔离区块、两轮顺序反转、逐调用用量归集，以及同一用例出现连续两次上游失败后只发一次取消请求。

| 真实35B冒烟首轮 | 会话 | 结果 | 已记录输入 / 输出Token |
|---|---:|---|---:|
| 普通问答 | 154 | 通过 | 123 / 678 |
| RAG | 155 | 通过，引用`vpn.md`。一次超时后在35B重试成功 | 303 / 2377 |
| 只读工单 | 156 | 通过，查到`IT-00008` | 4504 / 435 |
| 三专家协同 | 157 | 诊断完成，知识专家两次检索后达到轮次上限，工单专家未完成 | 8348 / 6843 |

首轮共13次上游调用，其中11次返回完整用量，合计13278输入Token、10333输出Token，已记录聊天调用预估¥0.03837680。两次超时的用量未知，四项均未切换备用模型。原始明细保存在`bench-35b-20261209-smoke.json`。

补测仅运行会话158，依次完成Diagnostic、Knowledge和Ticket三个专家，SSE最终正常结束。结果包含设备和VPN模拟状态、`vpn.md`中的30秒验证码说明，以及已有工单`IT-00008`的待处理状态。该用例一次Supervisor超时后在35B重试成功，未切备用。补测耗时295182ms，12次请求中11次返回用量，记录14635输入Token和15791输出Token，预估¥0.05638520。`bench-35b-20261209-smoke-retry.json`引用前三个已通过的用例，汇总跨文件用量时须按调用ID去重。两份冒烟报告合计25次请求，22次有用量，共27913输入Token和26124输出Token，已知部分预估¥0.09476200。

会话156正确取回`PENDING`，回答末尾另加了“等待人工审批”的推断。数据库业务状态与人工审批状态分开记录，当前验收以工具返回的业务状态为准。

#### 四方案正式实测与重复结果

2026-12-09北京时间10:59至11:27，三个只读任务按方案完整运行两轮，合计24个样本。八个方案区块均以主备熔断器CLOSED开始，并完成窗口复位。每次报告均通过模型调用日志确认实际使用35B，备用切换为0。门槛、每条调用记录与两轮明细保存在[bench-35b-20261209-comparison.json](bench-35b-20261209-comparison.json)。

| 方案 | 第一轮 / 第二轮达标 | 合计 | P50 / 平均耗时 | 已记录输入 / 输出Token | 有用量 / 请求 | 已知预估费用 |
|---|---:|---:|---:|---:|---:|---:|
| FIXED_WORKFLOW | 3/3 · 2/3 | 5/6 | 85.21s / 112.14s | 93769 / 38776 | 47/48 | ¥0.16159080 |
| SINGLE_AGENT | 2/3 · 2/3 | 4/6 | 7.91s / 16.06s | 39213 / 6064 | 16/16 | ¥0.03509000 |
| MULTI_AGENT | 3/3 · 3/3 | 6/6 | 25.61s / 84.82s | 43925 / 26591 | 39/40 | ¥0.10266120 |
| AUTO | 3/3 · 3/3 | 6/6 | 20.02s / 64.52s | 34589 / 24088 | 28/28 | ¥0.09091720 |

单Agent在两轮跨领域任务均达到轮次上限，未执行工单查询（会话164、179）。固定工作流第二轮的只读工单题同样达到轮次上限（会话181）。会话166和180各有一次90秒流式超时，随后由同一35B重试成功。延迟统计含失败样本和重试时间。该结果覆盖3个任务、每方案2次重复，比较范围为这批样本。

正式实验132次上游请求，130次收到完整用量，合计211496输入Token、95519输出Token，已知聊天调用预估¥0.39025920。与两份冒烟报告按调用ID去重合计157次请求，152次有用量，共239409输入Token、121643输出Token，已知部分预估¥0.48502120。超时请求的未知用量、单独连接探测及RAG模型调用不计入这些费用。18573工单总数仍为13，旧实验文件及`.env`的校验值与运行前一致。

