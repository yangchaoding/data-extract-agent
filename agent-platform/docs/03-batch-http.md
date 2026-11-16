# 批量 HTTP 抽取、异步任务、存储和观测

## 这个功能是做什么的

业务系统上传识别结果（PaddleOCR-VL 或 Xiaomi-OCR 的 JSON）或纯文本（txt），服务立即返回任务 ID，在后台按 skill 抽取。调用方通过任务 ID 查进度、取结果、取消或删除，也可以让规则按文档标题和关键词选择 skill。

一份文档的抽取可能需要几分钟，适合用这个异步接口。上传的文件、任务状态和抽取结果会保存在本机目录，服务重启后仍然能查询。本篇用 PaddleOCR-VL 的结果演示；Xiaomi-OCR 和 txt 的提交方法、出处的区别见 [04-read-txt-xiaomi-ocr.md](04-read-txt-xiaomi-ocr.md)。PDF、图片、Word、Excel 的读取按方案后续阶段实施。

全部接口：

| 方法和地址 | 用途 | 成功时 |
|---|---|---|
| `POST /api/v1/extractions` | 提交抽取任务 | 202，响应头 `Location` 是查这个任务的地址；幂等键对上了、返回的是原任务时是 200 |
| `GET /api/v1/extractions` | 列出任务，新提交的在前。`status` 只要某个状态的，`limit` 最多几个（1 到 200，默认 50） | 200 |
| `GET /api/v1/extractions/{id}` | 一个任务的状态和每份文档的情况。加 `?results=true` 带上抽取结果 | 200 |
| `GET /api/v1/extractions/{id}/documents/{index}/result` | 一份文档的抽取结果 | 200 |
| `POST /api/v1/extractions/{id}/cancellation` | 取消：给任务提交一个取消请求，不用带请求体 | 200 |
| `DELETE /api/v1/extractions/{id}` | 删除任务（记录、提交上来的文件、结果） | 204，没有内容 |
| `POST /api/v1/documents` | 把文档读进来看一看，不调用模型，不建任务。见 [01-read-paddleocr-vl.md](01-read-paddleocr-vl.md) | 200 |
| `POST /api/v1/chunks` | 看文档会被切成哪几片，不调用模型 | 200 |
| `POST /api/v1/routings` | 只按规则选 skill，回出结论和依据，不抽取 | 200 |
| `GET /api/v1/skills` | 现有的 skill | 200 |
| `GET /actuator/health`、`GET /actuator/metrics` | 健康检查和指标 | 200 |

请求和回应都是 JSON（上传文件时也可以用 multipart 表单）。**请求不用带令牌，也不用带 `Authorization`**。出错时回应的样子统一是 `{"error": {"code": "…", "message": "…"}}`，各种状态码见"常见问题"。

接口是 RESTful 的写法：地址是资源的名字，不放动词；做什么由 HTTP 方法表示。所以"取消"是给任务提交一个取消请求（`POST …/cancellation`），"选 skill"回来的是选的结论（`POST /api/v1/routings`）。2026-11-16 之前这两个地址是 `…/cancel` 和 `/api/v1/route`，已经改掉，旧地址回 404。

## 开始之前

- JDK 21、Maven，以及能运行脚本的 Python 3。
- 项目自带的 `personnel-appointment` skill，在项目的 `skills/` 目录下，服务默认用的就是它。
- 示例任免表 `samples/personnel_form_1.6.json`，以及三页合同 `src/test/resources/fixtures/paddle/sample_contract/`。这些材料都是虚构的。
- 一个 OpenAI 兼容的模型接口。本篇用 `tools/demo_model.py` 在本机提供假模型，便于离开内网也能复现。

下面的命令在 `agent-platform/` 目录执行，使用 PowerShell。2026-11-16 已用 JDK 21 实际执行本篇第 1 到 5 步和观测命令；全量构建的 360 项测试全部通过。要先构建：

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\.jdks\openjdk-21.0.2"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
mvn package
```

JDK 放在其他位置时修改第一行。构建成功后生成 `target/agent-platform-0.1.0-SNAPSHOT.jar`。

## 操作步骤

### 第 1 步：启动假模型

在第一个终端执行：

```powershell
python tools/demo_model.py --port 9599
```

启动时会打印：

```text
假模型服务已启动：http://127.0.0.1:9599/v1 （只认识示例任免表，按 Ctrl+C 停止）
```

它只按正则回答这份任免表，不能说明真实模型的准确率。文档读取、切片、提示词、证据核对、出处、排队和存储都由正式的 Java 代码完成。

### 第 2 步：启动 HTTP 服务

在第二个终端设置好 JDK 21，执行：

```powershell
java -jar target/agent-platform-0.1.0-SNAPSHOT.jar --agent.llm.base-url=http://127.0.0.1:9599/v1 --agent.llm.model=demo --agent.store.dir=data/demo-http
```

日志里出现这一行就是启动好了：

```text
服务已启动：http://0.0.0.0:8080（别的机器可以连；接口不核对调用方的身份，谁能连过来由网络或网关来管）。skill 目录 D:\Developer\Projects\Personal\claudecode-Fable-5\agent-platform\skills，任务存在 D:\Developer\Projects\Personal\claudecode-Fable-5\agent-platform\data\demo-http
```

服务在所有网卡的 8080 端口上监听，本机用 `http://127.0.0.1:8080` 调用，本次演示的文件保存在 `data/demo-http/`。后面三个参数都是为了演示加的：前两个把模型接口指到假模型，第三个把演示的任务和平时的分开存。什么参数都不带也能启动，那时用的是 `application.yml` 里的配置。

使用真实模型时，把 `agent.llm.base-url` 和 `agent.llm.model` 改成部署的配置。模型主机要在 `agent.llm.allowed-hosts` 中，本机地址自动允许。服务启动时检查模型配置，不会先发一条模型请求。

### 第 3 步：运行完整演示

在第三个终端执行：

```powershell
python tools/demo_http.py --base-url http://127.0.0.1:8080
```

脚本会依次调用下面各个接口，检查回应，最后删除它创建的两个任务。以下为 2026-11-16 在刚启动的服务上实际运行的完整输出；脚本只打印稳定的摘要，任务 ID、时间和完整哈希通过请求检查但不打印：

```text
skills: [{"name":"personnel-appointment","version":1,"extractable":true}]
documents: [{"name":"personnel_form_1.6","title":"干部任免审批表","pages":2,"blocks":3,"reader":"paddle-ocr-vl-json"},{"name":"sample_contract","title":"软件开发服务合同","pages":3,"blocks":28,"reader":"paddle-ocr-vl-json"}]
chunks: [{"name":"personnel_form_1.6","pages":2,"chunks":1}]
routings: [{"name":"personnel_form_1.6","skill":"personnel-appointment","method":"rule","score":0.88},{"name":"sample_contract","skill":null,"method":"none","score":null}]
submit: {"http":202,"documents":2}
idempotency: {"http":200,"sameTask":true}
conflict: {"http":409,"code":"conflict"}
batch: {"status":"partial","documents":[{"name":"personnel_form_1.6","status":"succeeded"},{"name":"sample_contract","status":"unrouted"}],"llmCalls":4}
result: {"name":"林致远","ok":22,"unverified":0,"missing":4,"fileHashMatches":true,"filePages":[1,2]}
unrouted-result: {"http":409,"code":"conflict"}
multipart: {"http":202,"status":"succeeded","name":"multipart-form"}
health: {"status":"UP","storeUsable":true}
metrics: {"queued":0.0,"running":0.0,"llmInFlight":0.0,"llmWaiting":0.0,"llmCalls":8.0}
delete: {"tasks":2,"http":204}
```

`llmCalls` 是本次进程启动以来的累计值。上面在刚启动的服务上演示；同一个服务重复运行时它继续增加。

合同被标成 `unrouted`，因为现在只有任免表的 skill。服务没有拿任免表字段去抽合同，也没有为合同调用模型。一份成功、一份未能选出 skill，整个任务为 `partial`。

### 第 4 步：在自己的调用方里提交

演示脚本可以先生成同样的批量请求文件，便于用 curl 或业务系统调试：

```powershell
python tools/demo_http.py --write-request data/demo-request.json
curl.exe -s -i -H "Content-Type: application/json" --data-binary "@data/demo-request.json" http://127.0.0.1:8080/api/v1/extractions
```

新任务回 `202 Accepted`，响应头 `Location` 是查任务的地址，响应体里有 `id`、`status`、`counts` 和 `documents`：

```text
HTTP/1.1 202
Location: /api/v1/extractions/ex4a5ebe070cf144319345c1b667f2f1e9
Content-Type: application/json
```

把实际返回的 `id` 记下来，每次提交都不一样。

请求的字段如下：

| 字段 | 给法 |
|---|---|
| `skill` | 指定名称，例如 `personnel-appointment`；写 `auto` 按规则选 |
| `documents` | 一组或多组文件。每组是 `{"name": "文档名", "files": [...]}`，`name` 可省略 |
| `documents[].files[]` | `{"name": "p1.json", "content": "文件的base64"}`；也可用 `json` 直接嵌入 OCR 对象或数组，或用 `text` 直接写 txt 的全文。`content`、`json`、`text` 选一个。文件名的扩展名要是 `.json` 或 `.txt` |
| `documents[].format` | 可省略（自动判断），或写 `auto`、`paddle-ocr-vl-json`、`xiaomi-ocr-json`、`plain-text`。写了而内容不是这种格式时回 400 |
| `options` | 可省略，支持 `chunkTokens`、`contextTokens`、`topK`、`maxRounds`、`route` |
| `idempotencyKey` | 可省略，1 到 200 个字符。同一个键和内容再次提交返回原任务，HTTP 为 200 |

PaddleOCR-VL 每页一个 JSON 时，把同一份文档的文件放在同一组。组内的不同文档会按原始文件名分开；如果给组指定了 `name`，这一组必须只读出一份文档。文件名不用带服务器路径。

`POST /api/v1/documents`、`/api/v1/chunks`、`/api/v1/routings` 收的 `documents` 是同一种写法。

`Idempotency-Key` 请求头也能给幂等键。请求头和请求体都给时必须相同。同一个键用于不同的 skill、引擎参数、文档名或文件内容时回 409；任务删除后，这个键可以再次用于新任务。

`options.route` 控制抽取引擎的片段定位；`skill: "auto"` 控制选哪套字段定义。并发数、模型地址和 skill 目录由服务配置，调用方不能在请求中覆盖。

只传一组文件，也可以用 multipart：

```powershell
curl.exe -s -F "skill=personnel-appointment" -F "name=my-form" -F "files=@samples/personnel_form_1.6.json" http://127.0.0.1:8080/api/v1/extractions
```

每页一个文件时重复写 `-F "files=@文件路径"`。这几个文件算一组。表单里的引擎参数直接写 `-F "topK=5"`，不放在 `options` 中。

### 第 5 步：轮询、取结果、取消和删除

下面把 `实际返回的任务ID` 换成第 4 步得到的 ID：

```powershell
$taskId = "实际返回的任务ID"
curl.exe -s "http://127.0.0.1:8080/api/v1/extractions/$taskId"
```

`queued`、`running` 时等一会儿再查。任务结束后，成功文档的 `documents[].index` 是取结果用的序号，从 0 开始：

```powershell
curl.exe -s "http://127.0.0.1:8080/api/v1/extractions/$taskId/documents/0/result" -o data/demo-result.json
```

也可以在查任务时加 `?results=true`，成功文档的 `documents[].result` 会包含结果，没有结果的文档这一项是 `null`。日常轮询用默认的不带结果的请求即可。

取消用：

```powershell
curl.exe -s -X POST "http://127.0.0.1:8080/api/v1/extractions/$taskId/cancellation"
```

排队的文档立刻取消；执行中的文档会被打断，需要稍后再次查状态。取消的响应可能仍为 `running`，这时 `cancelRequested` 为 true。取消前已经成功的文档保留结果。已经结束的任务再取消，结果不变。

任务全部结束后删除：

```powershell
curl.exe -i -X DELETE "http://127.0.0.1:8080/api/v1/extractions/$taskId"
```

成功回 204。记录、输入文件和结果都会删除，之后再查这个任务回 404；还没结束的任务回 409，需要先取消并等它停下来。

## 结果怎么看

### 任务和文档的状态

| 状态 | 含义 |
|---|---|
| `queued` | 等待执行 |
| `running` | 正在执行，或一部分已完成，其余仍等待 |
| `succeeded` | 抽取流水线执行成功，有结果 |
| `partial` | 任务里一部分文档成功，其余失败或未能确定 skill |
| `failed` | 执行失败，文档的 `error` 是原因 |
| `unrouted` | 没能确定 skill，`routing.candidates` 和 `reason` 给出依据 |
| `canceled` | 被取消；已经成功的文档仍可取结果 |

任务的 `counts` 分别统计这些文档状态。`usage` 记录 `llmCalls`、`promptTokens`、`completionTokens`；每份结束的文档还有 `elapsedMs`。任务成功表示流水线完成，仍要检查抽取字段。

抽取结果里是 `document`、`schema`、`skill`、`routing`、`files`、`data`、`fields`、`summary` 这几项。各项和字段状态的含义见 [02-extract-by-skill.md](02-extract-by-skill.md)：`ok` 表示值逐字来自引用的原文位置；`unverified` 表示核对未通过；`missing` 表示没找到。`summary.needs_review` 里的字段需要复核。

### 规则路由与出处

`routing.method` 为 `explicit` 时是调用方指定，为 `rule` 时是规则选择，为 `none` 时未能确定。`score` 是规则得分，候选里的标题和关键词说明命中了什么。规则得分不是模型置信度。

`files` 列出上传文件的 ID、文件名、大小、SHA-256 和对应文档的页码。每个字段、列表项的 `locator.file_id`、`file_hash` 指向证据所在的文件，`evidence_regions` 指向页和版面块。证据跨多个文件时，文件层指向开头那一页，其余页可按 `files[].pages` 查。

当前的文件是上传的识别结果或 txt。PaddleOCR-VL 提供的框细到版面块，Xiaomi-OCR 只到页，txt 给的是行号（`files[].pages` 为空）；`value_regions` 仍为空；原始 PDF、扫描图像以及单元格、字的细坐标按后续阶段接入。

### 存储与重启

本次演示的存储目录是：

```text
data/demo-http/<任务ID>/
  record.json                  任务、幂等键、文档状态和用量
  files/input/<组序号>/...     原样保存的上传文件
  files/result/<文档序号>.json 抽取结果
```

不指定 `agent.store.dir` 时，任务存在项目目录下的 `data/tasks`。这个相对路径按项目目录算，不按启动时的当前目录算：在 `agent-platform` 目录下用 `java -jar` 启动、在别的目录下启动、在 IDE 里启动，用的都是同一处，启动日志里"任务存在"后面写的是实际的位置。把 jar 拿到别处部署时按 jar 所在的目录算，也可以把这一项写成绝对路径。

停掉服务后用同样的 `agent.store.dir` 启动，已结束的任务继续可查，未完成的文档重新排队，从头执行该文档。服务在处理同一文档时连续异常退出三次，会把它标成失败，需要确认服务稳定后重新提交。

缩小队列容量后，历史积压仍逐份恢复；恢复时会核对输入的 SHA-256，文件被改过则该文档失败，避免给新内容的抽取结果盖上旧文件哈希。

`agent.tasks.retention-days` 默认 30，已经结束且超过保留期的任务会自动删除。设为 0 不自动清理。此实现用于单个实例；不要让多个进程同时处理同一存储目录。

### 观测

```powershell
curl.exe -s http://127.0.0.1:8080/actuator/health
curl.exe -s http://127.0.0.1:8080/actuator/metrics/agent.extraction.llm.calls
```

健康检查的 `components.tasks.details` 包括排队数、执行数、模型并发，以及任务存储是否可写、剩余磁盘空间。

| 指标 | 用途 |
|---|---|
| `agent.extraction.queued`、`agent.extraction.running` | 排队与正在处理的文档数 |
| `agent.llm.inflight`、`agent.llm.waiting` | 正在调用模型与等并发名额的调用数 |
| `agent.extraction.documents` | 结束的文档数，按 skill 和状态分 |
| `agent.extraction.duration` | 文档执行耗时，按 skill 和状态分 |
| `agent.extraction.llm.calls` | 模型调用次数，按 skill 分 |
| `agent.extraction.llm.tokens` | token 数，按 skill 和输入、输出分 |

日志记录任务 ID、文档名、状态、用量和耗时。指标在服务重启后重新累计，持久化任务里的用量仍保留。假模型的 token 数是字符数估算；真实模型时用接口回传的 usage。

## 常见问题

**要不要带令牌。** 不用。接口不核对调用方的身份，请求里带不带 `Authorization` 都一样，带了也没有人看。

**别的机器怎么调用。** 服务默认在所有网卡上监听（`server.address` 是 `0.0.0.0`），不用另外配置：别的机器把地址里的 `127.0.0.1` 换成这台机器的地址就能调用。别的机器连不上时，多半是这台机器的防火墙拦住了：Windows 上第一次这样启动会弹出防火墙的询问，要点"允许"；没弹或者当时点了取消，就在防火墙里给这个端口加一条入站规则。**能连到这个端口的都可以提交文档、取走结果、删除任务**，而结果里是个人信息，所以服务只放在内网用，不部署到公网。只想让本机连时，启动时加 `--server.address=127.0.0.1`，也可以用环境变量 `AGENT_SERVER_ADDRESS`；启动日志里"服务已启动"那一行的括号里会写明是只有本机能连，还是别的机器可以连。按调用方授权和场景码属于 Skill 中心阶段。（实际试过的是：用打包后的 JAR 按默认配置启动，在这台机器上用它的局域网地址调用，读取和列 skill 的接口都回 200。没有从另一台机器上连过来试，防火墙那一段没有验证。）

**回 400。** 请求缺字段、参数错误、上传空文件、扩展名不是 `.json` 或 `.txt`、JSON 不是认识的识别结果、指定的 `format` 和内容对不上、skill 不存在，都会当场拒绝。响应格式为 `{"error":{"code":"bad_request","message":"具体原因"}}`，拒绝的提交不留下任务。

**回 404、405、415。** 404 是没有这个任务、任务里没有这份文档，或者地址写错了；405 是这个地址不支持这种方法（例如对 `/api/v1/documents` 发 GET）；415 是 `Content-Type` 既不是 `application/json` 也不是 `multipart/form-data`。

**回 409。** 和任务现在的状况冲突：幂等键用在了不同的内容上、任务没结束就删、这份文档没有结果（还没做完、失败了或者没能选出 skill）。`message` 里写着是哪一种。

**回 413。** 默认最多 20 组文档、200 个文件、单文件 8 MB、文件合计 32 MB。大小由 `agent.api.max-*` 配置；正文还有为 base64 和请求外层预留空间的长度上限。分几次提交，或调整服务配置。

**回 411。** 请求使用了 `Transfer-Encoding: chunked`。接口要求上传时提供 `Content-Length`；常规 curl、脚本里的字节请求会自动给出长度。

**回 503，`error.code` 为 `queue_full`。** 排队容量满了，等 `Retry-After` 指定的秒数再提交。重复请求继续使用原来的幂等键。`agent.tasks.workers` 控制同时处理的文档数，`agent.llm.max-concurrency` 控制整个服务的模型并发。

**任务是 `unrouted`。** 查看候选和依据，选择适合的 skill 明确提交，或给新文档类型添加清单和字段定义。当前不自动调用模型分类，不用通用字段兜底。

**想在任务完成后回调业务系统。** `callback` 还不支持，提交这种字段会回 400。当前用任务 ID 轮询；HTTP 也不接受 `scenario`、`allowUnrouted` 等后续阶段的字段。

**改了 skill 是否要重新加载。** 不用。清单和字段定义在使用时从目录读取，新任务会看到修改；同一任务已准备的抽取定义会共用。服务不缓存 skill，所以没有"重新加载"这样的接口。

**演示超时。** 脚本默认每个任务等 90 秒，可加 `--timeout 300`。先检查服务、假模型是否都在运行；使用真实模型时，耗时取决于模型。演示失败时脚本会尽力取消、删除自己创建的任务，清理失败的任务 ID 打在标准错误里。
