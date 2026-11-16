# agent-platform

通用 agent 平台的 Java 实现（Spring Boot）。第一个能力是文档抽取：读取识别结果，按 skill 定义抽取数据，并把每个值拿回原文核对。

**应用启动之后是一个 HTTP 服务，所有功能都通过 REST 接口使用**（启动方法和接口一览见下面的"运行"）。没有命令行命令；接口不用带令牌。

**这个项目用到的文件都在本目录下**：代码、配置、skill（`skills/`）、示例数据（`samples/`）、教程（`docs/`）、方案（[SPRINGBOOT_SERVICE_DESIGN.md](SPRINGBOOT_SERVICE_DESIGN.md)），运行时产生的任务文件也存在本目录的 `data/` 下。构建、测试、运行都不需要本目录之外的东西，把这个目录单独拿出去也能用。

仓库根目录下的 Python 实现（`src/extract_agent`）是参考实现，这里的代码是照着它移植的，并用它做基准来测试。只有一处要用到它：重新生成差分测试的基准数据（见"测试"一节），平时用不着。

## 现在做到哪了

| 阶段 | 内容 | 状态 |
|---|---|---|
| 0 | 工程骨架、分层规则测试、出处（坐标）模型 | 已完成 |
| 1 | 读取 PaddleOCR-VL 的识别结果 | 已完成 |
| 2 | 文本比对、检索、切片 | 已完成 |
| 3 | 字段定义、提示词、数值与核对、模型客户端 | 已完成 |
| 4 | 按 skill 定义完成抽取 | 已完成，用真实模型跑过示例任免表；出处的精度还没收尾（见下） |
| 5 | 批量 HTTP 接口、异步任务、文件存储、观测、规则路由 | 已完成（单实例文件存储），使用方法见 [阶段五教程](docs/03-batch-http.md) |
| 6 | 读取其他识别结果：txt、Xiaomi-OCR | 已完成，使用方法见 [阶段六教程](docs/04-read-txt-xiaomi-ocr.md)；真实的 Xiaomi-OCR 结果和真实模型读 txt 的效果还没有验证（见下） |
| 7 及以后 | 见方案第 19 节 | 未开始 |

阶段 4 在真实模型上的验证（2026-11-12，内网的 `cb-llm`，示例任免表）：

- **结果和假模型服务跑出来的一致**：通过 22，未通过核对 0，未找到 4，4 次调用。Python 版用同一份表、同一个模型跑出来的值也相同。抽取流程和 Python 版的一致性另外用录播验证过（31 个用例，提示词逐字相同、结果相同）。
- **这个模型默认带思考，一份表要将近 3 分钟。** 关掉思考（`agent.llm.enable-thinking`，见 [docs/02-extract-by-skill.md](docs/02-extract-by-skill.md) 的"抽取很慢"）之后值完全相同，半分钟左右。默认没有关。
- **只验证了这一份虚构的、识别得很干净的样例。** 真实的任免表还没有跑过；关思考对准确率有没有影响，要拿真实的表对比之后才知道。
- 教程里的输出仍然是用假模型服务跑的：不在内网也能照着重现。真实模型的结果在值上相同，不同的是 token 用量、原文摘抄的写法，以及多行的栏（简历、年度考核结果）值里是真正的换行。

阶段 5 提供了这些功能：

- 应用启动之后就是 HTTP 服务；通过 JSON 或 multipart 上传一份或多份 PaddleOCR-VL 识别结果，提交后立即返回任务 ID。
- 按文档进入有界队列并执行，可轮询、取结果、取消、删除；幂等键防止重复抽取，同时提交同一幂等键也只建一个任务。一份文档失败或未确定 skill，其余文档继续处理。
- 文件、任务状态、结果保存在 `agent.store.dir`，重启后未完成的文档重新排队；已完成的结果和幂等键保留。可按保留天数自动清理。
- `skill: "auto"` 按标题和关键词规则选 skill，结果带候选、得分和依据；无法确定时返回 `unrouted`。
- `/actuator/health` 检查任务存储，`/actuator/metrics` 提供排队数、执行数、模型并发、调用次数、token 和耗时。
- HTTP 结果的 `files` 和 `locator` 填入识别结果文件的 ID、SHA-256 和页码映射，补齐出处的文件层。

阶段 5 已在 2026-11-13 验收：JDK 21 下 `mvn package` 通过，276 项测试全部成功；使用打包后的 JAR 和本机假模型实际跑过教程的演示脚本及 curl 步骤，验证批量部分成功、幂等、multipart、结果溯源、指标和任务清理。测试与演示都不依赖真实模型服务。

阶段 6 提供了这些功能：

- 读 Xiaomi-OCR 的识别结果（`.json`）和纯文本（`.txt`）。格式自动判断：同样是 `.json`，按内容分出是哪个引擎的结果；一次可以混着传几种来源。
- 读取、切片、选 skill、抽取的接口都能用。JSON 请求里 txt 可以直接写在 `text` 里，`format` 可以指定格式，指定了而内容对不上时回 400。
- Xiaomi-OCR 没有坐标，出处只到页（`PAGE`）；两页的表格列数相同时拼成一张，每一行仍记着自己在第几页。
- txt 没有页，出处是行号（`LINE`）：结果里是 `lines`，`locator` 里是 `line`、`line_end`。标题、表格、段落按规则认。

阶段 6 在 2026-11-14 验收：JDK 21 下 `mvn package` 通过，363 项测试全部成功；用打包后的 JAR 和本机假模型实际跑过教程里的命令行和 HTTP 步骤。还没有做到的：

- **真实的 Xiaomi-OCR 结果只读过一份**（两页的任免表，放在本机的 `samples/real/` 下；那是真实的人事材料，这个目录不提交）。它读成标题、两张表和一段正文：两页的表分别是 7 列和 6 列，所以没有拼。教程和测试用的示例是照着它的样子造的虚构数据。
- **Xiaomi-OCR 丢掉单元格里的换行，这一点读取器补不回来。** 简历这类一格多行的内容会连成一片，抽出来的状态仍是 `ok`，要人工复核（方案 7.11 的问题 2）。
- **真实模型读 txt 和 Xiaomi-OCR 结果的效果没有测过。** 假模型只认表格写法，txt 示例在它上面是 14 项通过、12 项未找到，这个数字说明不了真实模型。
- txt 的结构是按规则猜的（方案 7.9），编号不规范、用空格对齐的表格会认不出来。

**2026-11-16 调整：接入方式只留 HTTP，接口按 RESTful 的习惯来，项目用到的文件都收进本目录。** 原来不带参数启动时执行的是命令行（打印用法就退出），要加 `serve` 才是服务；现在启动就是服务。具体改了这些：

- 命令行入口（`inspect`、`chunks`、`skills`、`extract`）删掉了。原来只有命令行能做的"把文档读进来看一眼"，加了接口 `POST /api/v1/documents`；其余三个本来就有对应的接口。
- 接口的令牌校验删掉了：没有 `agent.api.token` 这项配置，请求不用带 `Authorization`。"在别的机器能连的地址上监听、又没配令牌时拒绝启动"这道检查也跟着没有了。
- **默认在所有网卡上监听，别的机器也能调用，不做限制**（`server.address` 默认是 `0.0.0.0`）。原来默认是 `127.0.0.1`，只有本机能连；服务只在内网用、不部署到公网，按使用方的要求放开了。只想让本机连时改回 `127.0.0.1`。
- 命令行才有的两样没有保留：直接给一份字段定义文件（`--schema`）、临时换模型接口（`--model`、`--base-url`）。前者改成把字段定义做成一个 skill（放进 skill 目录就能用，不用重启），后者在启动服务时用 `--agent.llm.base-url`、`--agent.llm.model` 定。请求来自网络，这两样不能由调用方指定。
- **接口地址里不放动词。** 地址是资源的名字，做什么由 HTTP 方法表示。有两个地址原来是动词，改了：`POST /api/v1/route` 改成 `POST /api/v1/routings`，`POST /api/v1/extractions/{id}/cancel` 改成 `POST /api/v1/extractions/{id}/cancellation`。**旧地址没有保留，再调用会回 404。** 其余的接口本来就是这种写法，没有动。
- **项目用到的文件都放在本目录下，不再用仓库根目录的东西。**
  - skill 从仓库根目录的 `.claude/skills/` 搬到了 `skills/`，字段定义也放进了 skill 自己的目录（`skills/personnel-appointment/schema.yaml`），不再指向根目录的 `examples/schemas/`。根目录的 `.claude/skills/` 里留下的是 Claude Code 给 Python 版用的那份说明，和这里没有关系了。
  - 方案 `SPRINGBOOT_SERVICE_DESIGN.md` 搬进了本目录。
  - 教程里用的合同示例改用本目录里已有的那一份（`src/test/resources/fixtures/paddle/sample_contract/`），不再用根目录的 `examples/`。
  - 两份真实的识别结果从根目录搬到了 `samples/real/`（不提交）。
  - 忽略规则放在本目录自己的 `.gitignore` 里。
- **配置里的相对路径按项目目录算，不按启动时的当前目录算**（`agent.store.dir`、`agent.skills.dir`）。原来在 IDE 里直接运行时当前目录是仓库根目录，任务会存到仓库根目录的 `data/tasks`，和 `java -jar` 用的不是同一处。现在从哪启动，用的都是本目录下的 `data/tasks` 和 `skills`。jar 拿到别处运行时按 jar 所在的目录算，也可以用 `agent.home` 写明。
- 日志改回 Spring Boot 默认的样子（打到标准输出，带启动横幅和启动信息）。原来全部打到标准错误输出、关掉横幅，是为了不混进命令行的输出。

这次调整带来一个要留意的地方：**任免表的字段定义现在有两份**，这里的 `skills/personnel-appointment/schema.yaml` 和 Python 版的 `examples/schemas/personnel_appointment.yaml`，改了一边不会自动带上另一边。`ExtractServiceTest` 会拿这里的一份和测试输入里从 Python 版复制来的那一份比较，内容不一样了测试就失败。

验收：JDK 21 下 `mvn package` 通过，360 项测试全部成功（命令行的 27 项测试删掉了，它们检查的读取、切片、抽取结果改成通过 HTTP 接口检查）；用打包后的 JAR 和本机假模型把四篇教程里的步骤重新跑了一遍。启动方式实际试过三种：在仓库根目录下执行 `java -jar agent-platform/target/…jar`；照 IDE 的做法，在仓库根目录下用 `target/classes` 直接运行主类；把 jar 拷到别的目录运行。前两种用的都是本目录下的 `skills` 和 `data/tasks`，仓库根目录下没有多出任何文件；第三种用的是 jar 旁边的 `skills` 和 `data/tasks`，旁边没有 `skills` 时拒绝启动并说明原因。没有验证的：没有在 IntelliJ IDEA 里点"运行"试过，上面"照 IDE 的做法"是在命令行里用同样的类路径和当前目录启动的。监听改成默认所有网卡之后又构建了一次（360 项测试全部成功），用打包后的 JAR 按默认配置启动，在这台机器上分别用 `127.0.0.1` 和它的两个网卡地址调用，读取和列 skill 的接口都回 200；没有从另一台机器上连过来试（那还要看这台机器的防火墙放不放行）。

**当前部署是单个实例、本机文件存储。** 文件哈希指向提交的识别结果或 txt；原始 PDF、扫描件的留存和展示会在后续读取阶段接入。证据位置最细到版面块（PaddleOCR-VL 是 `BLOCK`，Xiaomi-OCR 是 `PAGE`，txt 是 `LINE`），值本身的精细位置（单元格、字）等待读取器提供，因此 `value_regions` 仍为空。

规则路由只实现方案 9.4 的第一级。模型分类、按调用方授权、场景码和 Skill 中心按后续阶段实施；HTTP 不支持回调，也不接受调用方指定模型地址、skill 目录或并发数。

模型接口（`LlmClient`）在阶段 3 定了，skill 的清单（`skill.yaml`）在阶段 4 定了。工具接口要到阶段 11 才第一次用到，到那时再定，免得现在凭空设计出来以后又改。

已经能用的功能和教程见 [docs/README.md](docs/README.md)。

## 环境

- JDK 21
- Maven 3.6.3 或更高

`mvn` 用的 JDK 由环境变量 `JAVA_HOME` 决定。版本不对时构建会直接报错，并提示需要 JDK 21。

## 构建

先把 `JAVA_HOME` 指向 JDK 21。用 IntelliJ IDEA 下载的 JDK 一般在用户目录的 `.jdks` 下。

Windows 命令提示符：

```
set "JAVA_HOME=C:\Users\你的用户名\.jdks\openjdk-21.0.2"
mvn package
```

PowerShell：

```
$env:JAVA_HOME="C:\Users\你的用户名\.jdks\openjdk-21.0.2"
mvn package
```

Git Bash：

```
export JAVA_HOME="C:/Users/你的用户名/.jdks/openjdk-21.0.2"
mvn package
```

构建会跑全部测试，生成 `target/agent-platform-0.1.0-SNAPSHOT.jar`。只想打包、不跑测试时用 `mvn package -DskipTests`。

**关于依赖下载：** `.mvn/settings.xml` 是只对本项目生效的 Maven 配置，它不设任何镜像，直接从 Maven 中央仓库下载。这样做是因为有的机器在 Maven 的全局配置里设了镜像，镜像失效之后什么都下载不了。公司有内部仓库的话，在这个文件的 `<mirrors>` 里加上。

## 运行

启动服务：

```
java -jar target/agent-platform-0.1.0-SNAPSHOT.jar
```

不用带参数。也可以在 IDE 里直接运行 `com.cb.agent.AgentPlatformApplication`。日志里出现"服务已启动：http://0.0.0.0:8080…"就是好了（`0.0.0.0` 表示所有网卡都在监听），这一行同时写着实际用的 skill 目录和任务存储目录；按 Ctrl+C 停止。

接口是 RESTful 的写法：地址是资源的名字，做什么由 HTTP 方法表示，结果由状态码表示；请求和回应都是 JSON（上传文件时也可以用 multipart 表单），出错时回应统一是 `{"error": {"code": "…", "message": "…"}}`。

接口一览（本机调用时都在 `http://127.0.0.1:8080` 下，别的机器把 `127.0.0.1` 换成这台机器的地址；请求不用带令牌）：

| 方法和地址 | 用途 | 成功时 |
|---|---|---|
| `POST /api/v1/extractions` | 提交抽取任务，立即返回任务。会调用模型，文档的内容会发给模型接口 | 202，`Location` 是查这个任务的地址 |
| `GET /api/v1/extractions` | 列出任务 | 200 |
| `GET /api/v1/extractions/{id}` | 任务的状态和每份文档的情况 | 200 |
| `GET /api/v1/extractions/{id}/documents/{index}/result` | 一份文档的抽取结果 | 200 |
| `POST /api/v1/extractions/{id}/cancellation` | 取消任务 | 200 |
| `DELETE /api/v1/extractions/{id}` | 删除任务 | 204 |
| `POST /api/v1/documents` | 把识别结果读进来，回出读成了什么样。不调用模型 | 200 |
| `POST /api/v1/chunks` | 看文档会被切成哪几片。不调用模型 | 200 |
| `POST /api/v1/routings` | 按规则会选中哪个 skill，依据是什么。不调用模型 | 200 |
| `GET /api/v1/skills` | 现有的 skill | 200 |
| `GET /actuator/health`、`GET /actuator/metrics` | 健康检查和指标 | 200 |

收文档的四个接口（`extractions`、`documents`、`chunks`、`routings`）请求的写法相同：JSON 里的 `documents`，或者用 multipart 表单上传 `files`。例如：

```
curl -s -F "files=@samples/personnel_form_1.6.json" http://127.0.0.1:8080/api/v1/documents
curl -s -F "skill=personnel-appointment" -F "files=@samples/personnel_form_1.6.json" http://127.0.0.1:8080/api/v1/extractions
```

配置在 `application.yml` 里，每一项都可以用环境变量或者启动参数（`--配置项=值`）改，常用的几项：

| 配置项 | 环境变量 | 默认 | 含义 |
|---|---|---|---|
| `server.port` | `AGENT_SERVER_PORT` | 8080 | 端口 |
| `server.address` | `AGENT_SERVER_ADDRESS` | 0.0.0.0 | 在哪个地址上监听。默认是所有网卡，本机和别的机器都能连；只想让本机连时改成 127.0.0.1 |
| `agent.llm.base-url`、`agent.llm.model` | `EXTRACT_LLM_BASE_URL`、`EXTRACT_LLM_MODEL` | 内网的 `cb-llm` | 模型接口。主机要在 `agent.llm.allowed-hosts` 里，否则服务拒绝启动 |
| `agent.store.dir` | `AGENT_STORE_DIR` | `data/tasks` | 任务存在哪 |
| `agent.skills.dir` | `AGENT_SKILLS_DIR` | `skills` | skill 的目录 |
| `agent.home` | `AGENT_HOME` | 不写，程序自己定 | 程序目录，上面两项写的相对路径按它算 |

**`agent.store.dir`、`agent.skills.dir` 写的相对路径按程序目录算，不按启动时的当前目录算。** 程序目录不用配置：从构建输出运行时（IDE 里直接运行，或者 `java -jar target/…jar`）就是本目录，所以默认用的是本目录下的 `data/tasks` 和 `skills`，在哪个目录下执行命令都一样。把 jar 拿到别处部署时，程序目录是 jar 所在的目录：把 `skills` 目录和 jar 放在一起，或者把这两项写成绝对路径。

**接口不核对调用方的身份，监听也不做限制。** 默认在所有网卡上监听（服务只在内网用，不部署到公网），能连到这个端口的机器都可以提交文档、取走结果；只想让本机连时把 `server.address` 改成 `127.0.0.1`。模型接口、存储目录、skill 目录、并发数只能在服务这边配置，HTTP 请求不能指定。

详细的步骤和输出的解释：读取见 [docs/01-read-paddleocr-vl.md](docs/01-read-paddleocr-vl.md) 和 [docs/04-read-txt-xiaomi-ocr.md](docs/04-read-txt-xiaomi-ocr.md)，抽取一份文档见 [docs/02-extract-by-skill.md](docs/02-extract-by-skill.md)，批量提交、全部接口、存储和观测见 [docs/03-batch-http.md](docs/03-batch-http.md)。

## 测试

```
mvn test
```

测试包括以下几类：

| 类别 | 测什么 | 在哪 |
|---|---|---|
| 差分测试 | 同样的输入，Java 版的结果和 Python 版逐项相同 | `*GoldenTest`、`TableParserTest` 的前半部分 |
| 录播测试 | 抽取的整条流程：发给模型的每一条提示词和 Python 版逐字相同，调用的次数和顺序相同，最后的结果相同 | `ExtractionParityTest` |
| 单元测试 | Java 版特有的行为：单元格里的换行、标题的识别、跨页表格每一行的来源、出处、skill 的加载、程序目录和相对路径怎么算、任务的排队与恢复 | `PaddleOcrVlJsonReaderTest`、`TableParserTest`、`DocumentLoaderTest`、`ProvenanceTest`、`SkillLoaderTest`、`ExtractServiceTest`、`AppHomeTest`、`ExtractionTaskServiceTest` 等 |
| 分层规则 | 包之间的依赖方向没有被破坏 | `LayerRulesTest` |
| 装配 | 不给任何参数，整个应用能启动，启动之后是 HTTP 服务，各层接得上 | `AgentPlatformApplicationTests` |
| HTTP 服务 | 在本机随机端口通过真实 HTTP 调用，检查接口的地址和方法、读取、切片、上传、异步任务、抽取结果、异常和观测；配置写错时拒绝启动 | `api/http/*IntegrationTest`、`ServerConfigTest` |

测试都不调用真实的模型。假模型有三种，在 `src/test/java/.../testsupport` 下：`RuleLlm` 按正则在给出的片段里找答案，`ScriptedLlm` 按写好的脚本回复，`ReplayLlm` 按 Python 版录下来的回复回答。

### 差分测试的基准数据

基准数据由 `tools/make_golden.py` 生成：它用 Python 版处理一批输入，把结果存到 `src/test/resources/golden/` 下，输入存到 `src/test/resources/fixtures/` 下。Java 的测试读同样的输入，结果必须和存下来的相同。生成好的数据已经提交在本目录里，构建和测试直接用，不需要 Python。

**这个脚本是整个项目里唯一要用到本目录之外的东西的地方**：它要调用仓库根目录的 Python 版（`src/extract_agent`），并从根目录的 `examples/` 复制输入。它做的事就是"拿 Python 版当基准"，没法不依赖 Python 版。

什么时候要重新生成：改了 Python 版的读取、表格、文本工具、抽取流程，或者要加新的用例。在仓库根目录执行：

```
.venv\Scripts\python agent-platform\tools\make_golden.py
```

加用例的办法写在这个脚本开头的说明里。

重新生成之后，`golden/chunks.json` 里个别检索得分的最后一位小数可能和上次不同：Python 里集合的遍历顺序每次运行不一样，浮点数累加的先后也就不一样。测试比较得分时留了余量，不受影响；这种变化可以不提交。

Java 版有四处是故意和 Python 版不一样的，这些地方不做差分测试，由单元测试覆盖：

| 不同之处 | 原因 |
|---|---|
| 表格单元格里的换行保留下来（Python 版压成了空格） | 一格里分行写的内容（简历的各段经历）丢了换行就分不开了 |
| 文档最前面的图题、表题当作文档标题 | 真实的 1.6 输出里，文档标题被版面模型判成了图题 |
| 跨页的表格记着每一行在哪一页、哪个框 | Python 版拼接之后只留第一页的框，第二页的值带着第一页的坐标 |
| 抽取结果里每个值多一项 `locator`，页码和框给的是证据所在的那一页 | Python 版对跨页表格里的值给的都是"第 1-2 页"和第一页的框。录播测试比较结果之前会把这一处按 Python 版的口径还原 |

## 目录结构

```
agent-platform/
  pom.xml
  README.md
  SPRINGBOOT_SERVICE_DESIGN.md 整体方案
  .gitignore                   本项目的忽略规则
  .mvn/                        只对本项目生效的 Maven 配置
  skills/                      skill：每个子目录一个，里面是清单（skill.yaml）、做法说明（SKILL.md）、字段定义
    personnel-appointment/     干部任免审批表
  samples/                     示例数据（虚构的）。samples/real/ 放本机的真实材料，不提交
  docs/                        使用教程，一个功能一篇
  tools/                       make_golden.py 生成差分测试的基准数据；demo_model.py 假模型；demo_http.py 接口演示
  data/                        运行时产生：任务的文件和结果（data/tasks）。不提交
  src/main/java/com/cb/agent/
    AgentPlatformApplication   应用入口：启动 HTTP 服务
    api/http/                  接入层：REST 控制器、请求解析、请求大小限制、统一异常
    app/document/              应用层：读取文档这个用例
    app/extract/               应用层：抽取编排、异步任务、文件出处
    core/trace/                出处模型：位置、粒度、文字的来源
    core/llm/                  模型接口、用量、全局并发闸门
    core/skill/                skill 清单加载、规则路由
    core/store/                任务存储接口
    capability/document/       文档读取
      model/                   统一文档模型：Document、Block、Table
      reader/                  读取器接口；标题层级的推断；去掉排版标记
        paddle/                PaddleOCR-VL 的 JSON 读取器
        xiaomi/                Xiaomi-OCR 的 JSON 读取器
        text/                  纯文本读取器
      table/                   表格解析：HTML、OTSL、管道文本
      text/                    文本工具：token 估算、归一化
    capability/extract/        抽取：字段定义、提示词、引擎、数值与核对
    infra/llm/                 OpenAI 兼容模型客户端
    infra/store/               本机任务文件存储
    config/                    Spring 的装配；程序目录（AppHome）
  src/main/resources/          application.yml
  src/test/                    测试、输入（fixtures）、基准数据（golden）
```

## 分层

```
api  →  app  →  core、capability  ←  infra
```

| 包 | 放什么 | 约束 |
|---|---|---|
| `api` | REST 接口 | 只调 `app`，可以用文档模型，不直接调读取器 |
| `app` | 用例的编排 | 不依赖 `api` |
| `core` | 通用 agent 的核心接口 | 不依赖其他任何包，不依赖 Spring |
| `capability` | 能力，每个能力一个包 | 只依赖 `core`，不依赖 Spring |
| `infra` | 模型客户端、文件存储等的实现 | 不被 `core`、`capability` 引用 |
| `config` | 把上面这些装配起来 | |

这些约束由 `LayerRulesTest` 检查。加新代码时如果它挂了，失败信息里会写明是哪个类引用了不该引用的类。

## 约定

- **所有功能都通过 HTTP 接口提供，不做命令行。** 应用启动就是服务。
- **接口用 RESTful 的写法。** 地址是资源的名字（名词、复数），不放动词；做什么由 HTTP 方法表示，结果由状态码表示。增删改查之外的动作做成资源下面的一样东西（取消是给任务提交一个 `cancellation`）。加接口时同时改 `HttpApiIntegrationTest` 里的那张接口清单和这里、教程 03 的接口表。
- **项目用到的文件都放在本目录下，不放在仓库根目录。** 新加的 skill、示例、文档、脚本都放在这里；配置里的相对路径按项目目录算。
- **所有代码都要有注释，用中文。** 公开的类和方法写文档注释；方法内部的注释解释为什么这样做；从 Python 版移植来的地方注明对应的函数。
- **每个功能都要有教程。** 放在 `docs/` 下，写法见 [docs/README.md](docs/README.md)。
- **不可见的字符、长得相似的标点不直接写在源码里**，用 `\uXXXX` 的写法。例如不换行空格、零宽字符、各种横线和引号。直接写在源码里看不出对不对。
