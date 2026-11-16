# 按 skill 的定义抽取数据（干部任免审批表）

## 这个功能是做什么的

把 OCR 识别结果变成结构化数据：把一份文档交给服务，服务按一个 skill 的字段定义把值抽出来，每个值附上**原文摘抄**和**在原件上的位置**，并标明有没有通过程序的核对。

抽取要调用模型，一份文档要几十秒到几分钟，所以接口是异步的：提交之后立刻得到一个任务 ID，再拿着它查状态、取结果。

这一篇用仓库里现成的 `personnel-appointment`（干部任免审批表）这个 skill 走一遍，只讲抽一份文档最短的那条路。换成别的 skill 时请求完全一样，只换 `skill` 的值。批量提交、自动选 skill、幂等、取消、存储和观测见 [03-batch-http.md](03-batch-http.md)。

什么时候该用：手上有 PaddleOCR-VL 的识别结果（一个 JSON，或者每页一个 JSON；Xiaomi-OCR 的结果和 txt 也行，见 [04-read-txt-xiaomi-ocr.md](04-read-txt-xiaomi-ocr.md)），要按固定的字段清单把内容抽出来入库或复核。

什么时候不该用：

- 手上是 PDF、图片、Word——先要识别或读取，见 [01-read-paddleocr-vl.md](01-read-paddleocr-vl.md)；
- 只是想把识别结果看一遍、确认读对了——用 `POST /api/v1/documents` 和 `POST /api/v1/chunks`，不调用模型，当场出结果；
- 字段清单还没定——先写一份字段定义（照着 [skills/personnel-appointment/schema.yaml](../skills/personnel-appointment/schema.yaml) 改），做成一个 skill 再试，做法见"常见问题"里的"想换一份字段定义试试"。

## 开始之前

- JDK 21，构建过一遍（见 [01-read-paddleocr-vl.md](01-read-paddleocr-vl.md) 的"第 1 步：构建"）；
- **一个模型接口**。文档的全文会发给它，所以要看清楚发到哪去了：
  - 默认用 `application.yml` 里配的内网服务（`agent.llm.base-url`，默认 `http://10.10.10.123:9503/v1`）；
  - 启动服务时用 `--agent.llm.base-url=地址` 换一个，或者用环境变量 `EXTRACT_LLM_BASE_URL`、`OPENAI_BASE_URL`；
  - 接口地址的主机要在 `agent.llm.allowed-hosts` 名单里（本机地址总是允许）。不在名单里时服务拒绝启动，并告诉你加什么；
  - **模型接口只能在启动服务时定，HTTP 请求里不能指定**：否则调用方可以让文档被发到别处。
- 示例数据：`samples/personnel_form_1.6.json`（虚构的一份两页任免表，PaddleOCR-VL 1.6 的输出）；
- skill 在项目的 `skills/` 目录下，服务默认用的就是它（配置项 `agent.skills.dir`）。

**手边没有模型服务时**，可以用仓库里的假模型服务把流程走一遍（它只认识这份示例表）。它只按正则回话，不能说明真实模型的效果，但读取、切片、拼提示词、核对证据、定位出处、汇总结果这些走的都是正式的代码。下面的操作步骤就是用它跑的。

下面的命令都在 `agent-platform` 目录下执行，用 Git Bash 的写法；在 PowerShell 里把 `curl` 写成 `curl.exe`。2026-11-16 用 JDK 21 实际执行过，贴出来的是真实的输出。

## 操作步骤

### 第 1 步：启动假模型和服务

第一个窗口启动假模型：

```bash
python tools/demo_model.py
```

```
假模型服务已启动：http://127.0.0.1:9599/v1 （只认识示例任免表，按 Ctrl+C 停止）
```

第二个窗口启动服务，让它的模型接口指到假模型：

```bash
java -jar target/agent-platform-0.1.0-SNAPSHOT.jar --agent.llm.base-url=http://127.0.0.1:9599/v1 --agent.llm.model=demo
```

日志里出现"服务已启动：http://127.0.0.1:8080…"就是好了。用真实的模型服务时，去掉后面两个参数（用配置里的），或者换成你的地址和模型名。

后面的命令在第三个窗口执行。

### 第 2 步：看有哪些 skill

```bash
curl -s http://127.0.0.1:8080/api/v1/skills
```

```json
{"skills":[{"name":"personnel-appointment","version":1,"title":"干部任免审批表","description":"干部任免审批表（也叫任免表、干部任免表）：一到两页的大表，栏目有姓名、籍贯、出生年月、现任职务、拟任职务、拟免职务、简历、家庭成员及主要社会关系。不是合同、发票、年报。","extractable":true,"match":{"titleAny":["干部任免审批表","任免审批表"],"keywords":["拟任职务","拟免职务","呈报单位","家庭成员及主要社会关系"],"minKeywords":2}}]}
```

`extractable` 是 `true` 的可以用来抽取。`match` 是按规则自动选它的条件（见 [03-batch-http.md](03-batch-http.md)）。

每个 skill 是一个目录，一个 skill 用到的文件都在里面：`skill.yaml`（清单：名称、描述、字段定义在哪、引擎参数）、`SKILL.md`（做法说明）、`schema.yaml`（字段定义）。这一篇用的是 `skills/personnel-appointment/`。

### 第 3 步：先确认读进来的是这份表

```bash
curl -s -F "text=true" -F "files=@samples/personnel_form_1.6.json" http://127.0.0.1:8080/api/v1/chunks
```

回应的开头：

```json
{"chunkTokens":1000,"contextTokens":6000,"documents":[{"name":"personnel_form_1.6","pageCount":2,"tokens":1003,"chunkCount":1,"chunks":[{"id":"c1","section":"","pages":"1-2","tokens":1005,"hasTable":true,"text":"# 干部任免审批表\n\n| 姓名 | 林致远 | 性别 | 男 | 出生年月（岁） | 1975.03（49岁） | 照片 |\n| 民族 | 汉族 | 籍贯 | 山东济南 | 出生地 | 山东青岛 | 照片 |\n…
```

这一步不调用模型。确认三件事：文档名对不对、内容完不完整、切成几片（`chunkCount`）。任免表大约 1000 token，整份放进一次调用，通常是 1 片；`hasTable` 是 `true` 说明这张表被认成了表格。`text=true` 是让回应带上每一片的文字，不写就只有概况。

### 第 4 步：提交

```bash
curl -s -i -F "skill=personnel-appointment" -F "files=@samples/personnel_form_1.6.json" http://127.0.0.1:8080/api/v1/extractions
```

- `skill` 是用哪个 skill，写第 2 步里列出来的名称；
- `files` 是上传的文件。每页一个文件时每个文件写一个 `-F "files=@路径"`；
- `-i` 是把响应头也打印出来。

服务立刻回 `202 Accepted`，这时抽取还没做完：

```
HTTP/1.1 202
Location: /api/v1/extractions/ex558a65aa65e441b7b25e4fa07e986783
Content-Type: application/json

{"id":"ex558a65aa65e441b7b25e4fa07e986783","status":"running","skill":"personnel-appointment", … ,
 "counts":{"total":1,"queued":0,"running":1,"succeeded":0,"failed":0,"unrouted":0,"canceled":0},
 "documents":[{"index":0,"name":"personnel_form_1.6","status":"running","pageCount":2, … }]}
```

把 `id` 记下来，它是任务 ID，每次提交都不一样。响应头 `Location` 是查这个任务的地址。

假模型那个窗口里每收到一次调用会打印一行。这次是 4 次调用：一共 26 个字段，整份表是一片，一次调用最多抽 8 个字段，所以分成 8、8、8、2 四批。

```
收到一次调用：提示词 2572 字，回复 792 字
收到一次调用：提示词 3028 字，回复 747 字
收到一次调用：提示词 3098 字，回复 641 字
收到一次调用：提示词 2810 字，回复 583 字
```

### 第 5 步：查状态，取结果

下面把 `任务ID` 换成第 4 步得到的 `id`：

```bash
curl -s http://127.0.0.1:8080/api/v1/extractions/任务ID
```

`status` 是 `queued`、`running` 时等一会儿再查。结束之后（节选）：

```json
{"id": "ex558a65aa65e441b7b25e4fa07e986783", "status": "succeeded", "skill": "personnel-appointment",
 "counts": {"total": 1, "queued": 0, "running": 0, "succeeded": 1, "failed": 0, "unrouted": 0, "canceled": 0},
 "usage": {"llmCalls": 4, "promptTokens": 11508, "completionTokens": 2763},
 "documents": [{"index": 0, "name": "personnel_form_1.6", "status": "succeeded",
                "skill": {"name": "personnel-appointment", "version": 1},
                "routing": {"skill": "personnel-appointment", "method": "explicit", "score": null, "reason": "调用方指定", "candidates": []},
                "error": null, "elapsedMs": 1767,
                "summary": {"ok": 22, "unverified": 0, "missing": 4, "needs_review": [], "chunks": 1, "llm_calls": 4, "prompt_tokens": 11508, "completion_tokens": 2763}}]}
```

`documents[].summary` 就是这份文档的概况：通过 22，未通过核对 0，未找到 4。

取这份文档的结果。地址里的 `0` 是文档在任务里的序号（`documents[].index`）：

```bash
curl -s --create-dirs -o extract_out/personnel_form_1.6.json http://127.0.0.1:8080/api/v1/extractions/任务ID/documents/0/result
```

### 第 6 步：看结果

打开 `extract_out/personnel_form_1.6.json`。骨架是这样的（值照实贴，中间省略了一部分字段，坐标只留了四位小数）：

```json
{
  "document": "personnel_form_1.6",
  "schema": "personnel_appointment",
  "skill": { "name": "personnel-appointment", "version": 1 },
  "routing": { "skill": "personnel-appointment", "method": "explicit", "score": null, "reason": "调用方指定", "candidates": [] },
  "files": [ { "id": "f_3b68ed9e38b46461", "name": "personnel_form_1.6.json", "bytes": 7593, "sha256": "3b68ed9e…", "pages": [1, 2] } ],
  "data": {
    "姓名": "林致远",
    "出生年月（岁）": "1975.03（49岁）",
    "拟免职务": null,
    "家庭成员及主要社会关系": [ { "称谓": "妻子", "姓名": "苏婉清", "年龄": "47", "政治面貌": "中共党员", "工作单位及职务": "青岚市第二中学教师" }, … ]
  },
  "fields": {
    "姓名": {
      "status": "ok",
      "value": "林致远",
      "evidence": "| 姓名 | 林致远 | 性别",
      "chunk": "c1",
      "pages": "1",
      "bbox": [104, 257, 1083, 1453],
      "locator": {
        "file_id": "f_3b68ed9e38b46461",
        "file_hash": "sha256:3b68ed9e…",
        "origin": "OCR",
        "evidence_regions": [ { "page": 1, "box": [0.0873, 0.1526, 0.9093, 0.8628], "granularity": "BLOCK" } ],
        "value_regions": []
      }
    },
    "呈报单位": { "status": "ok", "value": "中共青岚市委组织部", "pages": "2", "…": "…" },
    "拟免职务": { "status": "missing", "value": null, "searched": "1/1" }
  },
  "summary": { "ok": 22, "unverified": 0, "missing": 4, "needs_review": [], "chunks": 1, "llm_calls": 4, "prompt_tokens": 11508, "completion_tokens": 2763 }
}
```

### 第 7 步：一次交几份

把几份文档的文件一起传上来，它们按"是哪个原始文件识别出来的"分成几份文档，每份单独抽。下面把示例任免表和三页的合同样例一起交，都指定用任免表的 skill：

```bash
C=src/test/resources/fixtures/paddle/sample_contract
curl -s -F "skill=personnel-appointment" -F "files=@samples/personnel_form_1.6.json" -F "files=@$C/sample_contract_0_res.json" -F "files=@$C/sample_contract_1_res.json" -F "files=@$C/sample_contract_2_res.json" http://127.0.0.1:8080/api/v1/extractions
```

任务结束之后查状态，两份文档各有各的概况（节选）：

```json
{"index": 0, "name": "personnel_form_1.6", "status": "succeeded", "summary": {"ok": 22, "unverified": 0, "missing": 4, "needs_review": [], …}}
{"index": 1, "name": "sample_contract", "status": "succeeded", "summary": {"ok": 0, "unverified": 0, "missing": 26, "needs_review": ["姓名"], …}}
```

第二份就是"拿错了 skill"的样子：合同不是任免表，26 个字段一个都找不到，必填的 `姓名` 进了复核清单。**它的状态仍然是 `succeeded`**：这个状态说的是抽取流程走完了，不是抽对了。

不知道一批文档各是什么类型时，把 `skill` 写成 `auto`，让服务按标题和关键词选；选不出来的文档不会被硬套一个 skill。见 [03-batch-http.md](03-batch-http.md)。

一份文档失败（比如模型调用出错）不影响其余的，失败的那一份 `status` 是 `failed`，`error` 里是原因。

任务用完之后删掉（记录、提交上来的文件、结果一起删）：

```bash
curl -s -X DELETE http://127.0.0.1:8080/api/v1/extractions/任务ID
```

## 结果怎么看

### `data` 和 `fields`

`data` 只有值，直接入库用。`fields` 是同一个值的完整记录：状态、值、原文摘抄、出处。**要看哪个值可不可信，看 `fields`，不要只看 `data`。**

### 三种状态

| status | 含义 | 怎么处理 |
|---|---|---|
| `ok` | 值逐字出自原文的这个位置 | 还要抽查，见下 |
| `unverified` | 有值，但没通过程序的核对，`issues` 里写着原因 | 对照 `evidence` 和原文，判断是值错了还是摘抄得不够逐字 |
| `missing` | 没找到，`data` 里是 `null` | 看 `searched`：`1/1` 说明全文都看过了。任免表里空栏很常见（拟免职务、专业技术职务经常空着），属于正常 |

`summary.needs_review` 是程序认为要人看一眼的字段：没通过核对的、必填却没找到的、过程中出过状况的（比如输出被截断、列表没收敛）。**这个清单是空的，不代表值都对**，见下面的"抽查"。

`ok` 的意思被刻意收窄成"值确实写在引用的那段原文里"，不是"保证取对了"。同一行里有几栏时（籍贯和出生地在一行、现任和拟任在一行），程序能确认值在这一行里，确认不了取的是哪一栏。所以 `personnel-appointment` 的 SKILL.md 第 4 节列了必须抽查的几处，照着看。

### 出处（`pages`、`bbox`、`locator`）

- `pages`、`bbox` 是给人看的：页码和版面框（像素）。这份表从第 1 页跨到第 2 页，`姓名` 在第 1 页、`呈报单位` 在第 2 页，各自给各自的页和那一页上那一段表格的框。列表字段的每一项在 `items` 里各有自己的出处。
- `locator` 给程序用：`file_id`、`file_hash` 说明证据在提交上来的哪个文件上（对着 `files` 看）；`origin` 说明文字是怎么来的（`OCR` 是识别出来的，`TEXT_LAYER`、`NATIVE` 是读出来的）；`evidence_regions` 是摘抄在原件上的位置（相对比例，0 到 1，原点在左上角），`granularity` 说明这个框有多准。
- PaddleOCR-VL 的结果 `granularity` 都是 `BLOCK`：它只给到版面块的框，整张表只有一个框。Xiaomi-OCR 没有坐标，是 `PAGE`；txt 是 `LINE`，这时没有 `pages` 和 `bbox`，给的是 `lines`（行号）。细到行、单元格的坐标要等读取器提供，`value_regions` 因此是空的。

### `skill`、`routing`、`files`

`skill` 是用的哪个 skill 的哪一版。`routing.method` 是 `explicit` 表示 skill 是调用方指定的。`files` 是这份文档出自提交上来的哪几个文件：文件名、大小、SHA-256，以及各自对应文档的哪几页。

### 抽查

照着 `skills/personnel-appointment/SKILL.md` 第 4 节做。要点：同一行里成对的字段（籍贯/出生地、全日制/在职教育、现任/拟任/拟免职务、审批机关意见/行政任免机关意见）要对着 `evidence` 看一眼取反了没有；家庭成员的项数要等于切片里填了内容的行数（表头行和空行不算）。

### 文件在哪里、要不要提交

任免表是人事材料，结果里有本人和家属的个人信息。它在两个地方：

- **服务这边**：提交上来的文件和抽取结果存在任务目录里（配置项 `agent.store.dir`，默认是项目目录下的 `data/tasks`，从哪启动都是这一处；服务启动时的日志里写着实际的位置）。任务结束 30 天之后自动删掉，也可以用 `DELETE` 马上删。
- **你这边**：用 curl 存下来的那个文件。

两处都不要提交进仓库。项目目录下的 `data/`、`extract_out/` 已经在项目的 `.gitignore` 里；写到别的目录时自己留意。

## 常见问题

**连不上模型接口**

任务的状态是 `failed`，文档的 `error` 里是原因。取这份文档的结果时回 409：

```json
{"error":{"code":"conflict","message":"文档 personnel_form_1.6 现在的状态是 failed，没有结果：模型接口调用失败：连不上模型接口 http://127.0.0.1:9/v1/chat/completions：java.net.ConnectException"}}
```

上面是故意把模型接口指到一个没人监听的地址试出来的。先确认机器能不能连到模型服务（`curl http://10.10.10.123:9503/v1/models`）；不在内网时，启动服务时用 `--agent.llm.base-url` 指向别处。服务启动时只检查模型接口的配置，不会去连，所以连不上是提交之后才知道的。

**接口地址不在允许的名单里**

服务起不来，日志里是：

```
***************************
APPLICATION FAILED TO START
***************************

Description:

模型接口 http://example.com/v1 的主机 example.com 不在允许的名单里。抽取时文档的内容会发给这个接口，所以只允许发往登记过的地址。确认可以发给它之后，把 example.com 加进配置 agent.llm.allowed-hosts（或者环境变量 EXTRACT_LLM_ALLOWED_HOSTS，多个用逗号隔开）。现在允许的是：[10.10.10.123]

Action:

改 application.yml 里对应的那一项，或者用环境变量、启动参数（--配置项=值）盖住它，然后重新启动。
```

这是有意拦住的：服务没有启动，文档不可能被发出去。确认那个服务可以接收这类材料之后，再把它加进名单。

**skill 的名字写错了**

提交时当场回 400，不会建任务：

```json
{"error":{"code":"bad_request","message":"没有名为 invoice 的 skill。现有的：personnel-appointment"}}
```

**`missing` 有 4 个，是不是漏了**

这份示例表里 `专业技术职务`、`拟免职务` 是空栏，`审批机关意见`、`行政任免机关意见` 表里根本没有，所以是 4 个 `missing`。看 `searched` 是 `1/1` 就说明全文都找过了。

**字段全 `missing`，一个都没找到**

多半是 skill 用错了（拿任免表的 skill 去抽合同），或者模型接口回的东西不是 JSON。看 `fields.<名字>.issues` 里的原话。

**抽取很慢，一份表要两三分钟**

多半是模型在思考。默认的内网模型是带思考的，每次调用先想一大段再给结果，时间和输出的 token 大部分花在这上面。启动服务时关掉思考：

```bash
java -jar target/agent-platform-0.1.0-SNAPSHOT.jar --agent.llm.enable-thinking=false
```

也可以用环境变量 `EXTRACT_LLM_ENABLE_THINKING=false`，或者改 `application.yml` 里的 `agent.llm.enable-thinking`。

- 不设（默认）：请求里不带这个参数，由模型服务自己决定；`false` 关掉；`true` 明确打开。
- 2026-11-12 在示例任免表上用真实模型比过：关掉之后抽出来的值完全相同，输出的 token 从一万五降到两千多，一份表从将近 3 分钟降到半分钟左右。
- **这只在一份干净的样例上验证过，所以默认没有关。** 真实的表识别有噪声，思考对"同一行取错栏"有没有帮助还不知道。关之前拿几份真实的表各跑一遍，对比两次的 `data` 和 `needs_review`。
- 它只对认 `chat_template_kwargs.enable_thinking` 的服务有用（vLLM 部署的 Qwen 等）。服务不认这个参数、直接返回 400 时，程序会去掉它重试，不会因此失败。

**输出被截断**

`issues` 里出现"模型的输出被截断，结果可能不全（调大 EXTRACT_LLM_MAX_TOKENS）"。程序会把这次的任务对半拆开重做（先少抽几个字段，再少看几个片段）；拆到最小还是放不下就记下来。处理办法是调大 `agent.llm.max-tokens`（环境变量 `EXTRACT_LLM_MAX_TOKENS`），重新启动服务。

**值里出现 `\n` 两个字符，不是换行**

表格里一格分几行写的内容（简历、年度考核结果），片段里就是写成 `\n` 两个字符的。模型照抄下来的话，值里也是字面的反斜杠加 n（假模型服务就是这样）；也有的模型会把它写成真正的换行（内网的 `cb-llm` 实测是这样）。两种写法都能通过核对。读结果时要统一的话，把 `\n` 两个字符换成换行即可。

**同一个值在两个字段里**

任免表同一行有好几栏，模型有可能取错栏。程序核对不出来，靠抽查。发现问题不要直接改结果文件——文件里的值都带着程序核对过的出处，手改的值没有；把字段、现在的值、原文那一行告诉用户，由用户决定重新提交还是手工更正。

**想换一份字段定义试试**

HTTP 请求里不能给字段定义文件的路径（那样调用方可以让服务去读任意文件），要把它做成一个 skill：

1. 在 skill 目录（项目的 `skills/`）下建一个子目录，目录名就是 skill 的名称（字母、数字、横线、下划线）；
2. 里面放 `skill.yaml`（清单，照着 `skills/personnel-appointment/skill.yaml` 改：`name` 要和目录名相同，`schema` 指向字段定义文件，相对路径按这个子目录算）、字段定义文件和 `SKILL.md`（做法说明）；
3. `GET /api/v1/skills` 里看到它之后，提交时把 `skill` 写成它的名称。

**不用重启服务**：清单和字段定义每次用到都是现读的，放进去、改了之后，下一次请求就用新的。清单写错了（键名拼错、指向的文件不存在）时，`GET /api/v1/skills` 会直接报出是哪个文件的哪一项。

只是改现有 skill 的字段时，直接改它指向的那份字段定义文件，改完重新提交。

**引擎参数**

提交时可以临时改这几项：`chunkTokens`（每片的大小上限）、`contextTokens`（一次调用里放多少原文；整篇不超过它时不切片）、`topK`（每个字段每一轮看几个片段）、`maxRounds`（一个字段最多找几轮）、`route`（写 `false` 时不让模型按目录定位，只用关键词检索）。表单里直接写成一项，例如 `-F "topK=8"`；JSON 请求里放在 `options` 里。不给就用 skill 清单里写的，再不给就用默认值。写得不在范围里时当场回 400，例如 `topK 要大于 0，现在是 0`。字段定义里可以按字段单独设 `top_k` 和 `exhaustive`。

同时处理几份文档、同时发几个模型调用，是部署时按模型服务的容量定的（`agent.tasks.workers`、`agent.llm.max-concurrency`），请求里不能改。
