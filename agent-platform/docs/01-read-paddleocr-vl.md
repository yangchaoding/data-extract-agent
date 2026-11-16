# 读取 PaddleOCR-VL 的识别结果

## 这个功能是做什么的

把 PaddleOCR-VL（v1、v1.5、v1.6）的识别结果 JSON 交给服务，服务把它读进来、整理成统一的文档结构，再把读成的样子回给你检查。它是抽取的第一步，本身不调用模型，当场就有结果。

接口是 `POST /api/v1/documents`。文档只在这一次请求里用，服务不存下来，也不建任务。

**什么时候用：**

- 拿到一批识别结果，想先确认读得对不对：页数、标题、表格有没有拼对。
- 抽取结果不对劲的时候，回来看模型看到的到底是什么。后面的抽取只能看到这里读出来的内容，这里读错了，怎么调字段定义都没用。
- 要把读出来的结构交给别的程序：回应本身就是 JSON。

**Xiaomi-OCR 的识别结果和 txt 也能读**，接口相同，格式自动判断，见 [04-read-txt-xiaomi-ocr.md](04-read-txt-xiaomi-ocr.md)。**现在还不能读的：** PDF、图片、Word、Excel、OFD。这些在后面的阶段做，进度见 [总目录](README.md)。

**读取时做了这些事：**

| 处理 | 说明 |
|---|---|
| 归一化版面类别 | PaddleOCR-VL 有二十多种版面类别，统一成标题、正文、表格、题注、脚注、印章、公式、目录八类 |
| 推断标题层级 | 按编号样式推断：第一章 → 一、 → （一）→ 1.1 |
| 页眉页脚去重 | 每页都有的页眉页脚只留第一次出现；只有页码的不要 |
| 拼接跨页的表格 | 上一页以表格结尾、下一页以表格开头、列数相同，就拼成一张 |
| 记住每一行的来源 | 拼接之后，每一行仍然记着自己在第几页、哪个框里 |
| 展开合并单元格 | 表格变成规整的网格，每一行都有完整的列 |

## 开始之前

**1. JDK 21。** 确认方法：

```
java -version
```

显示的不是 21 也没关系，只要机器上装了 JDK 21，把 `JAVA_HOME` 指向它就行。用 IntelliJ IDEA 下载的 JDK 一般在用户目录的 `.jdks` 下，例如 `C:\Users\你的用户名\.jdks\openjdk-21.0.2`。

**2. Maven 3.6.3 或更高。**

**3. curl，用来发请求。** Windows 10 及以后的版本自带，Git Bash 里也有。换成 Postman、IDE 里的 HTTP 客户端或者自己的程序都可以，请求的写法见下面各步。

**4. 示例数据。** 项目里带了两份，都是虚构的：

| 路径 | 内容 |
|---|---|
| `samples/personnel_form_1.6.json` | 一份两页的干部任免审批表。结构照着真实的 1.6 服务返回：每页一个响应，放在一个数组里 |
| `src/test/resources/fixtures/paddle/sample_contract/` | 一份三页的合同。每页一个文件，是 `save_to_json()` 保存出来的样子。它同时是测试用的输入，所以放在测试的目录里 |

下面的命令都在 `agent-platform` 目录下执行，用 Git Bash 的写法。`curl` 的那几条在 cmd 里可以照抄；在 PowerShell 里把 `curl` 写成 `curl.exe`（PowerShell 5 里 `curl` 是另一个命令的别名）。2026-11-16 用 JDK 21 实际执行过，贴出来的是真实的输出。

## 操作步骤

### 第 1 步：构建

先把 `JAVA_HOME` 指向 JDK 21，再打包。三种终端的写法不同，选你用的那一种：

**Windows 命令提示符（cmd）：**

```
set "JAVA_HOME=C:\Users\你的用户名\.jdks\openjdk-21.0.2"
mvn package
```

**PowerShell：**

```
$env:JAVA_HOME="C:\Users\你的用户名\.jdks\openjdk-21.0.2"
mvn package
```

**Git Bash：**

```
export JAVA_HOME="C:/Users/你的用户名/.jdks/openjdk-21.0.2"
mvn package
```

打包时会顺带跑一遍测试，大约三分钟。最后应该看到：

```
[INFO] Tests run: 360, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

生成的文件是 `target/agent-platform-0.1.0-SNAPSHOT.jar`。第一次构建要下载依赖，会多花几分钟。

### 第 2 步：启动服务

```
"$JAVA_HOME/bin/java" -jar target/agent-platform-0.1.0-SNAPSHOT.jar
```

在 cmd 里把 `"$JAVA_HOME/bin/java"` 换成 `"%JAVA_HOME%\bin\java"`，在 PowerShell 里换成 `& "$env:JAVA_HOME\bin\java"`。

不用带任何参数。十几秒之后日志里出现这一行，就是启动好了：

```
服务已启动：http://0.0.0.0:8080（别的机器可以连；接口不核对调用方的身份，谁能连过来由网络或网关来管）。skill 目录 D:\Developer\Projects\Personal\claudecode-Fable-5\agent-platform\skills，任务存在 D:\Developer\Projects\Personal\claudecode-Fable-5\agent-platform\data\tasks
```

`0.0.0.0` 表示所有网卡都在监听：本机用 `http://127.0.0.1:8080` 调用（后面的命令都是这样写的），别的机器把 `127.0.0.1` 换成这台机器的地址。

这个窗口要一直开着，服务就在里面运行；按 Ctrl+C 停止。后面的命令另开一个窗口执行。

三件事：

- **也可以在 IDE 里直接运行 `com.cb.agent.AgentPlatformApplication` 这个类**，不用配置程序参数。skill 目录和任务目录是按项目目录算的，不跟着启动时的当前目录变：IDE 一般把仓库根目录当作当前目录，在那里启动实际试过，日志里这一行和上面的一样，用的还是 `agent-platform` 下的 `skills` 和 `data/tasks`。
- **读取不调用模型。** 服务启动时会检查模型接口的配置（地址在不在允许的名单里），但不会去连，所以手边没有模型服务也能做这一篇。
- **接口不用带令牌，别的机器也能调用。** 默认在所有网卡上监听；只想让本机连、或者别的机器连不上时，见 [03-batch-http.md](03-batch-http.md) 的"常见问题"。

### 第 3 步：读一个文件

```
curl -s -F "files=@samples/personnel_form_1.6.json" --create-dirs -o data/read.json http://127.0.0.1:8080/api/v1/documents
```

- `-F "files=@路径"` 是把这个文件用 `files` 这个名字上传。`@` 不能少。
- `-o data/read.json` 把回应存成文件。`data/` 在 `.gitignore` 里，不会被提交。

回应是一行没有换行的 JSON，直接看很费劲。用编辑器打开之后格式化（IntelliJ IDEA 里是 Ctrl+Alt+L），或者用 Python 排好版另存一份：

```
python -m json.tool --no-ensure-ascii data/read.json data/read-pretty.json
```

`data/read-pretty.json` 有 331 行。开头是这份文档的概况：

```json
{
    "documents": [
        {
            "name": "personnel_form_1.6",
            "title": "干部任免审批表",
            "page_count": 2,
            "source": "personnel_form_1.6.json",
            "reader": "paddle-ocr-vl-json",
            "warnings": [
                "文档最前面的块类别是 figure_title，已当作文档标题：干部任免审批表",
                "表格单元格里字面的 \\n 已按换行处理"
            ],
            "pages": [
                {
                    "number": 1,
                    "width": 1191,
                    "height": 1684,
                    "file": "personnel_form_1.6.json"
                },
                {
                    "number": 2,
                    "width": 1191,
                    "height": 1684,
                    "file": "personnel_form_1.6.json"
                }
            ],
            "blocks": [ … ]
```

后面的 `blocks` 是三个版面块。每个块的主要几项（每个块压成了一行，省略了 `path`、`lead`、`regions`、`table`）：

```json
{"id": 0, "kind": "heading", "label": "figure_title", "text": "干部任免审批表", "page": 1, "page_end": null, "bbox": [364, 185, 805, 242], "level": 0, "tokens": 8}
{"id": 1, "kind": "table", "label": "table", "text": "| 姓名 | 林致远 | 性别 | 男 | …", "page": 1, "page_end": 2, "bbox": [104, 257, 1083, 1453], "level": null, "tokens": 982}
{"id": 2, "kind": "footnote", "label": "vision_footnote", "text": "填表人：中共青岚市委组织部", "page": 2, "page_end": null, "bbox": [138, 1457, 509, 1490], "level": null, "tokens": 13}
```

表格那个块另外有每一页上的位置，和每一行在第几页（坐标只留了四位小数）：

```json
"regions": [
    {"page": 1, "box": [0.0873, 0.1526, 0.9093, 0.8628], "granularity": "BLOCK"},
    {"page": 2, "box": [0.1058, 0.1122, 0.9278, 0.8634], "granularity": "BLOCK"}
],
"table": {
    "rows": [ … 19 行，每行 7 格 … ],
    "header_rows": 4,
    "explicit_header": false,
    "row_pages": [1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2]
}
```

这份示例里能看到三件事：

- 两页上的两张表被拼成了一张，19 行里 10 行在第 1 页、9 行在第 2 页，两页各有自己的位置。
- 标题被版面模型判成了图题（`figure_title`），读取时把它当成了文档标题，并在 `warnings` 里记了一笔。
- 表格单元格里的换行原来写成字面的 `\n`，读取时按换行处理了。

每一项的含义见下面的"结果怎么看"。

### 第 4 步：看表格被读成了什么样

表格块里有两样东西：`text` 是渲染好的管道表，以后模型看到的就是它；`table.rows` 是网格，每一行都有完整的列。

`text` 一行是表格的一行。节选其中三行：

```
| 简历 | 1993.09-1997.07 东岳大学经济学院经济学专业学习\n1997.07-2003.05 青岚市计划委员会综合科科员\n2003.05-2009.11 青岚市发展和改革委员会综合科副科长、科长\n…
| 奖惩情况 | 无 | 无 | 无 | 无 | 无 | 无 |
| 年度考核结果 | 2021：优秀\n2022：称职\n2023：优秀 | 〃 | 〃 | 〃 | 〃 | 〃 |
```

三处要认得：

- **一格里的内容重复出现**（"无"出现了六次）：原表里这一格横跨六列，展开之后每一列都写一遍。
- **`〃`**：横跨多列的内容超过 24 个字时不重复写，后面几列用这个"同上"符号代替。
- **`\n`**：一格里分几行写的内容，行与行之间用这个标记隔开。它是反斜杠和字母 n 两个字符，不是换行。

在 JSON 文件里看 `text` 时要多转一道弯：表格的行与行之间是真正的换行，JSON 里写作 `\n`；格子里的那个标记本身带着反斜杠，JSON 里写作 `\\n`。`table.rows` 的格子里存的是真正的换行，JSON 里写作 `\n`。

### 第 5 步：读每页一个文件的文档

识别结果是每页一个文件时，把这几个文件一起传上来，每个文件写一个 `-F`。命令比较长，先把合同示例所在的目录记到一个变量里（Git Bash 的写法；在 cmd、PowerShell 里把下面命令中的 `$C` 直接换成这个目录）：

```
C=src/test/resources/fixtures/paddle/sample_contract
curl -s -F "files=@$C/sample_contract_0_res.json" -F "files=@$C/sample_contract_1_res.json" -F "files=@$C/sample_contract_2_res.json" --create-dirs -o data/read-contract.json http://127.0.0.1:8080/api/v1/documents
```

三个文件读成了一份文档，每一页记着自己出自哪个文件（下面是整理过的节选）：

```json
{"name": "sample_contract", "title": "软件开发服务合同", "page_count": 3,
 "source": "sample_contract_0_res.json, sample_contract_1_res.json, sample_contract_2_res.json",
 "reader": "paddle-ocr-vl-json", "warnings": [],
 "pages": [{"number": 1, "width": 1240, "height": 1754, "file": "sample_contract_0_res.json"},
           {"number": 2, "width": 1240, "height": 1754, "file": "sample_contract_1_res.json"},
           {"number": 3, "width": 1240, "height": 1754, "file": "sample_contract_2_res.json"}]}
```

一共 28 个块，其中三个：

```json
{"id": 0, "kind": "text", "label": "header", "text": "星河智造科技有限公司 软件开发服务合同", "page": 1, "bbox": [120, 60, 1120, 96], "level": null, "path": []}
{"id": 1, "kind": "heading", "label": "doc_title", "text": "软件开发服务合同", "page": 1, "bbox": [380, 150, 860, 210], "level": 0, "path": []}
{"id": 7, "kind": "heading", "label": "paragraph_title", "text": "第一条 项目内容", "page": 1, "bbox": [120, 680, 420, 720], "level": 1, "path": ["第一条 项目内容"]}
```

几个文件怎么归成一份、什么时候会分成几份，见下面"一份文档还是多份文档"。

### 第 6 步：一次读多份

**把几份文档的文件一起传上来。** 它们按"是哪个原始文件识别出来的"分成几份文档：

```
curl -s -F "files=@samples/personnel_form_1.6.json" -F "files=@$C/sample_contract_0_res.json" -F "files=@$C/sample_contract_1_res.json" -F "files=@$C/sample_contract_2_res.json" http://127.0.0.1:8080/api/v1/documents
```

回应的 `documents` 里是两份，各有各的来源（节选）：

```json
{"name": "personnel_form_1.6", "title": "干部任免审批表", "page_count": 2, "source": "personnel_form_1.6.json"}
{"name": "sample_contract", "title": "软件开发服务合同", "page_count": 3, "source": "sample_contract_0_res.json, sample_contract_1_res.json, sample_contract_2_res.json"}
```

**要自己分组、给每份文档起名字时，用 JSON 请求。** 请求体是 `{"documents": [{"name": 文档名, "files": [文件…]}, …]}`，每一项是一份文档。写法和提交抽取时的 `documents` 完全相同，见 [03-batch-http.md](03-batch-http.md) 的第 4 步。表单上传时也可以用 `-F "name=文档名"` 起名字，前提是传上来的文件读出来正好是一份文档。

### 第 7 步：在 Java 代码里调用

读文件或目录：

```java
DocumentLoader loader = new DocumentLoader(List.of(new PaddleOcrVlJsonReader()));
List<Document> docs = loader.load(Path.of("samples/personnel_form_1.6.json"));

Document doc = docs.get(0);
doc.title();          // 文档标题
doc.pageCount();      // 页数
for (Block block : doc.blocks()) {
    block.kind();     // 类别
    block.text();     // 文字。表格是渲染好的管道表
    block.pages();    // 页码，例如 "1-2"
    block.regions();  // 在原件上的位置，每页一个
}
```

识别结果已经在内存里（比如刚从服务接口拿到）时，不用先存成文件：

```java
JsonNode result = …;   // 服务接口返回的 JSON
Document doc = new PaddleOcrVlJsonReader().fromResult(result, "文档名", "来源说明");
```

在 Spring 管理的类里，注入 `DocumentLoader`（读磁盘上的文件或目录），或者注入 `DocumentReadService`（读调用方传上来的一组文件，HTTP 接口用的就是它）。

## 结果怎么看

### 回应的字段

回应是 `{"documents": [文档…]}`，每份文档一项：

| 字段 | 含义 |
|---|---|
| `name` | 文档名。怎么取的见下面"一份文档还是多份文档" |
| `title` | 文档标题。没有识别出来时是 `null` |
| `page_count` | 页数 |
| `source` | 这份文档是从传上来的哪几个文件读出来的 |
| `reader` | 用的是哪个读取器。PaddleOCR-VL 的 JSON 是 `paddle-ocr-vl-json` |
| `warnings` | 读取时做了特别的处理才会有内容，见下面 |
| `pages` | 每一页的 `number`（页码）、`width` 和 `height`（页面图像的宽和高，像素；`bbox` 是按这个尺寸给的）、`file`（这一页出自哪个文件） |
| `blocks` | 版面块，按阅读顺序，见下表 |

每个块：

| 字段 | 含义 |
|---|---|
| `id` | 块的序号 |
| `kind` | 归一化之后的类别：`heading`（标题）、`text`（正文）、`table`（表格）、`caption`（题注）、`footnote`（脚注）、`seal`（印章）、`formula`（公式）、`toc`（目录） |
| `label` | PaddleOCR-VL 原来给的类别名 |
| `text` | 文字。表格是渲染好的管道表 |
| `page`、`page_end` | 起始页；跨页时的结束页，不跨页是 `null` |
| `bbox` | 识别结果给的框 `[x1, y1, x2, y2]`，单位是像素，原点在页面左上角。跨页的表格这里是第一页那一段的框 |
| `level` | 标题的层级，0 是文档标题；不是标题时是 `null` |
| `path` | 这个块在哪个章节下面，从外到内 |
| `lead` | 紧挨在它前面的题注和单位说明，例如"表1 …"、"单位：万元" |
| `tokens` | 估算的 token 数（中文一个字约 1 个）。各块加起来用来判断文档要不要切片 |
| `regions` | 在原件上的位置，每页一个：`page`、`box`（左、上、右、下，都是相对页面宽高的比例，0 到 1 之间）、`granularity`（精确到哪一级，PaddleOCR-VL 的结果都是 `BLOCK`） |
| `table` | 不是表格时是 `null`。是表格时有 `rows`（网格）、`header_rows`（表头几行）、`explicit_header`（表头是不是识别结果里明确标出来的）、`row_pages`（每一行在第几页） |

**`header_rows` 对栏目式的表不准。** 程序按普通的数据表来猜表头，干部任免审批表这种栏目式的表没有真正的表头，猜出来的行数没有意义，`text` 里那条 `| --- |` 分隔线也会落在表格中间。它上下的行地位相同，不影响抽取。

### `warnings` 里可能出现的话

| 提示 | 含义 | 要不要管 |
|---|---|---|
| `文档最前面的块类别是 figure_title，已当作文档标题：…` | 版面模型把文档标题判成了图题或表题，读取时改当标题用 | 看一眼引出来的那句话是不是真的标题。不是的话告诉开发人员 |
| `表格单元格里字面的 \n 已按换行处理` | PaddleOCR-VL 用反斜杠加 n 表示单元格里的换行，已经换成真正的换行 | 不用管 |

### 一份文档还是多份文档

| 传上来的 | 怎么分 | 文档名 | 页码 |
|---|---|---|---|
| 一个文件，里面是一页 | 一份 | 文件名去掉 `.json` 和末尾的 `_res` | 第 1 页 |
| 一个文件，里面是数组（每页一个响应） | 一份 | 同上 | 按数组里的顺序 |
| 一个文件，是合并成一页的结果 | 一份 | 同上 | 没有页码，只有总页数 |
| 几个文件 | 按每页里的 `input_path` 分。同一个原始文件的各页是一份 | 原始文件名去掉扩展名 | 按 `page_index` |
| 几个文件，文件里没有 `input_path` | 每个文件各算一份 | 文件名 | 第 1 页 |

最后一种情况要留意：逐页调用服务、每页存一个文件、又没有 `input_path` 时，每一页会被当成单独的一份文档。这时把各页的响应放进一个数组存成一个文件，像 `samples/personnel_form_1.6.json` 那样。

用 `name` 指定了文档名时，以指定的为准。

### 什么情况下两页的表格会拼成一张

要同时满足：

- 上一页的最后一个正文块是表格，下一页的第一个正文块也是表格（页眉、页脚、脚注、印章不算正文）；
- 两张表的列数相同，宽度相差不到一成；
- 下一页表格的上方只有"续表"字样，或者重复了上一页表格的题注和单位说明；
- 下一页的表格没有自己另外一套表头。下一页开头重复了上一页的表头时，重复的那几行会被去掉。

### 状态码

| 状态码 | 含义 |
|---|---|
| 200 | 读成功了 |
| 400 | 请求有问题：没传文件、文件不是认识的格式、多写了不认识的项。回应是 `{"error": {"code": "bad_request", "message": "原因"}}` |
| 413 | 文件或者整个请求太大。上限见 [03-batch-http.md](03-batch-http.md) 的"常见问题" |

只要有一个文件读不了，整个请求就回 400，前面已经读成功的也不返回，免得拿着不完整的结果继续往下做。

## 常见问题

| 现象 | 原因和处理 |
|---|---|
| 构建时报 `本项目需要 JDK 21` | `mvn` 用的不是 JDK 21。按第 1 步设置 `JAVA_HOME` |
| 服务起不来，日志里是 `Web server failed to start. Port 8080 was already in use.` | 8080 端口被别的程序占着，或者已经启动过一个了。停掉那一个，或者换个端口：启动命令后面加 `--server.port=8081`，请求的地址跟着改 |
| 服务起不来，日志里是 `skill 目录不存在：…` | 多半是把 jar 拿到别的目录运行了，旁边没有 `skills` 目录（相对路径按 jar 所在的目录算，报错里写着找的是哪）。把项目里的 `skills` 目录和 jar 放在一起，或者启动命令后面加 `--agent.skills.dir=目录`、设置环境变量 `AGENT_SKILLS_DIR` |
| curl 什么都没输出，`data/read.json` 也没有生成 | 服务没在运行，或者端口不对。去掉 `-s` 再执行一次能看到原因，例如 `curl: (7) Failed to connect to 127.0.0.1 port 8080 after 2048 ms: Couldn't connect to server` |
| 回 400：`没有上传文件。文件用 files 这个名字上传，可以有多个` | 上传用的名字不是 `files`。写成 `-F "files=@文件路径"` |
| 回 400：`文件 … 的扩展名不是 .json 或 .txt。…` | 给的不是识别结果。PDF、图片、Word、Excel 现在还读不了 |
| 回 400：`文件 …：认不出这个输入的格式（不是 PaddleOCR-VL 的识别结果：找不到 parsing_res_list；不是 Xiaomi-OCR 的识别结果：找不到 pages[].content）` | 这个 JSON 既不是 PaddleOCR-VL 的输出，也不是 Xiaomi-OCR 的输出 |
| 回 400：`表单里有不认识的项：…（认识的有：files、name）` | 多写了这个接口不认识的项。读取只认 `files` 和 `name` |
| 回应直接打在窗口里，中文是乱码 | 回应是 UTF-8 的。窗口用的不是 UTF-8 时（中文 Windows 的 cmd 和 PowerShell 默认是 GBK）会显示成乱码。照第 3 步用 `-o` 存成文件再看 |
| 一份文档的几页被当成了几份文档 | 每页一个文件，文件里又没有 `input_path`。见"一份文档还是多份文档" |
| 两页的表格没有拼成一张 | 对照"什么情况下两页的表格会拼成一张"逐条看。最常见的是两页的列数不一样，那是识别出来的表格结构不同 |
