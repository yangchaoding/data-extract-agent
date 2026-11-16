# 读取 Xiaomi-OCR 的识别结果和纯文本（txt）

## 这个功能是做什么的

除了 PaddleOCR-VL 的识别结果，现在还能读两种来源：

| 来源 | 文件 | 读取器的名字 |
|---|---|---|
| Xiaomi-OCR 的识别结果 | `.json`，服务返回的那个对象（里面是 `pages[].content`） | `xiaomi-ocr-json` |
| 纯文本 | `.txt` | `plain-text` |

读进来之后和 PaddleOCR-VL 的结果是同一种文档结构，后面的切片、选 skill、抽取都不用改，接口和请求的写法也相同。**格式是自动判断的**：同样是 `.json`，程序看内容分得出是哪个引擎的结果。

**三种来源能给出的东西不一样，选来源之前先看这张表：**

| | PaddleOCR-VL | Xiaomi-OCR | txt |
|---|---|---|---|
| 版面类别（标题、表格、脚注…） | 引擎给的 | 没有，按规则认 | 没有，按规则认 |
| 出处精确到 | 页和版面块的框 | **只到页，没有框** | **行号**，没有页 |
| 单元格里的换行 | 保留 | **丢失**，一格多行的内容连成一片 | 原文怎么写就怎么读 |
| 文字的来源（`origin`） | `OCR` | `OCR` | `NATIVE` |

要在原件上指出位置的文档，优先用 PaddleOCR-VL 的结果。

**现在还不能读的：** PDF、图片、Word、Excel、OFD，以及 Markdown（`.md`）。进度见 [总目录](README.md)。

## 开始之前

- 已经照 [01-read-paddleocr-vl.md](01-read-paddleocr-vl.md) 的第 1 步构建好了，`JAVA_HOME` 的设法也在那里。
- 示例数据，都是虚构的，内容是同一张干部任免审批表：

| 路径 | 内容 |
|---|---|
| `samples/personnel_form_xiaomi.json` | Xiaomi-OCR 格式，两页。由 `tools/make_xiaomi_sample.py` 从 PaddleOCR-VL 格式的那份示例改写而来，照着真实返回的样子：没有坐标、单元格里的换行丢失、全角标点变半角 |
| `samples/personnel_form.txt` | 纯文本。基本情况和家庭成员是制表符分列的表格，简历等各栏是"一、""二、"编号的小节 |

- 服务已经启动。读取（第 1 到 3 步）不调用模型，照 [01-read-paddleocr-vl.md](01-read-paddleocr-vl.md) 的第 2 步启动就行；第 4、5 步要调用模型，手边没有模型服务时用假模型，启动方法见 [02-extract-by-skill.md](02-extract-by-skill.md) 的第 1 步。

下面的命令都在 `agent-platform` 目录下执行，用 Git Bash 的写法；在 PowerShell 里把 `curl` 写成 `curl.exe`。2026-11-16 用 JDK 21 实际执行过，贴出来的是真实的输出。回应是一行没有换行的 JSON，下面贴的是整理过的节选；要看全的话加 `-o 文件` 存下来再看。

## 操作步骤

### 第 1 步：读 Xiaomi-OCR 的结果

```
curl -s -F "files=@samples/personnel_form_xiaomi.json" http://127.0.0.1:8080/api/v1/documents
```

这份文档的概况：

```json
{"name": "personnel_form_xiaomi", "title": "干部任免审批表", "page_count": 2,
 "source": "personnel_form_xiaomi.json", "reader": "xiaomi-ocr-json",
 "warnings": ["开头的一行没有标题标记，已按规则当作文档标题：干部任免审批表",
              "第 1 页末尾和第 2 页开头的表格列数相同，已拼成一张",
              "Xiaomi-OCR 的这种输出没有坐标，出处只能给到页"],
 "pages": [{"number": 1, "width": 1240, "height": 1754, "file": "personnel_form_xiaomi.json"},
           {"number": 2, "width": 1240, "height": 1754, "file": "personnel_form_xiaomi.json"}]}
```

三个版面块（`text` 截短了，表格的 `rows` 省略了）：

```json
{"id": 0, "kind": "heading", "label": "doc_title", "text": "干部任免审批表", "page": 1, "page_end": null, "bbox": null, "level": 0, "tokens": 8,
 "regions": [{"page": 1, "box": null, "granularity": "PAGE"}]}
{"id": 1, "kind": "table", "label": "table", "text": "| 姓名 | 林致远 | 性别 | 男 | 出生年月(岁) | 1975.03(49岁) | 照片 |\n| 民族 | 汉…", "page": 1, "page_end": 2, "bbox": null, "level": null, "tokens": 1042,
 "regions": [{"page": 1, "box": null, "granularity": "PAGE"}, {"page": 2, "box": null, "granularity": "PAGE"}],
 "table": {"rows": [ … 19 行，每行 7 格 … ], "header_rows": 4, "explicit_header": false, "row_pages": [1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2]}}
{"id": 2, "kind": "text", "label": "text", "text": "填表人:中共青岚市委组织部", "page": 2, "page_end": null, "bbox": null, "level": null, "tokens": 13,
 "regions": [{"page": 2, "box": null, "granularity": "PAGE"}]}
```

和 PaddleOCR-VL 格式的那份示例（[01](01-read-paddleocr-vl.md) 第 3 步）对着看：

- 同样是 2 页、一张 19 行的跨页表格，第 1 页 10 行、第 2 页 9 行。
- 每个块的 `bbox` 都是 `null`，`regions` 里的 `box` 也是 `null`，`granularity` 是 `PAGE`。
- 括号、冒号是半角的（`出生年月(岁)`、`填表人:`），这是引擎识别的结果，读取时不改。
- 第 2 页最后那一行在 PaddleOCR-VL 里是脚注，这里是正文：没有版面类别，分不出来。

表格块的 `text` 里，其中两行：

```
| 简历 | 1993.09-1997.07 东岳大学经济学院经济学专业学习1997.07-2003.05 青岚市计划委员会综合科科员2003.05-2009.11 青岚市发展和改革委员会综合科副科长、科长…
| 年度考核结果 | 2021:优秀2022:称职2023:优秀 | 2021:优秀2022:称职2023:优秀 | …
```

**简历的五段经历连成了一片，中间没有任何分隔。** 这是这种输出的固有问题，读取器补不回来，见下面"Xiaomi-OCR 要留意的三件事"。

### 第 2 步：读 txt

```
curl -s -F "files=@samples/personnel_form.txt" http://127.0.0.1:8080/api/v1/documents
```

概况：

```json
{"name": "personnel_form", "title": "干部任免审批表", "page_count": null,
 "source": "personnel_form.txt", "reader": "plain-text",
 "warnings": ["开头的一行没有标题标记，已按规则当作文档标题：干部任免审批表"],
 "pages": []}
```

一共 13 个块，前四个（`text` 截短了，表格的 `rows` 省略了）：

```json
{"id": 0, "kind": "heading", "label": "doc_title", "text": "干部任免审批表", "level": 0, "path": [], "tokens": 8,
 "regions": [{"page": null, "box": null, "line": 1, "line_end": 1, "granularity": "LINE"}]}
{"id": 1, "kind": "table", "label": "table", "text": "| 姓名 | 林致远 | 性别 | 男 | 出生年月（岁） | 1975.03（49岁） |\n| --- | --- |…", "level": null, "path": [], "tokens": 238,
 "regions": [{"page": null, "box": null, "line": 3, "line_end": 10, "granularity": "LINE"}],
 "table": {"rows": [ … 8 行，每行 6 格 … ], "header_rows": 1, "explicit_header": false,
           "row_pages": [null, null, null, null, null, null, null, null], "row_lines": [3, 4, 5, 6, 7, 8, 9, 10]}}
{"id": 2, "kind": "heading", "label": "paragraph_title", "text": "一、简历", "level": 1, "path": ["一、简历"], "tokens": 4,
 "regions": [{"page": null, "box": null, "line": 12, "line_end": 12, "granularity": "LINE"}]}
{"id": 3, "kind": "text", "label": "text", "text": "1993.09-1997.07 东岳大学经济学院经济学专业学习\n1997.07-2003.05 青岚市计划委员会综合科科…", "level": null, "path": ["一、简历"], "tokens": 119,
 "regions": [{"page": null, "box": null, "line": 13, "line_end": 17, "granularity": "LINE"}]}
```

txt 没有页：`page_count` 是 `null`，`pages` 是空的，每个块的 `page`、`bbox` 都是 `null`。每个块写的是它在文件的第几行到第几行（`line`、`line_end`），表格另外记着每一行的行号（`row_lines`）。

### 第 3 步：一次传几种来源

```
curl -s -F "files=@samples/personnel_form_1.6.json" -F "files=@samples/personnel_form_xiaomi.json" -F "files=@samples/personnel_form.txt" http://127.0.0.1:8080/api/v1/documents
```

三份示例各读成一份文档，各用各的读取器（节选）：

```json
{"name": "personnel_form_1.6", "page_count": 2, "reader": "paddle-ocr-vl-json", "source": "personnel_form_1.6.json"}
{"name": "personnel_form_xiaomi", "page_count": 2, "reader": "xiaomi-ocr-json", "source": "personnel_form_xiaomi.json"}
{"name": "personnel_form", "page_count": null, "reader": "plain-text", "source": "personnel_form.txt"}
```

顺序是先 PaddleOCR-VL 的，再 Xiaomi-OCR 的，最后 txt；同一种来源里按文件名排。传上来的每个文件都必须读得了：有一个哪个读取器都不认识，整个请求回 400，并说明是哪个文件。

### 第 4 步：抽取

和 PaddleOCR-VL 的结果用法相同。两个文件一起交，让服务按规则选 skill：

```
curl -s -F "skill=auto" -F "files=@samples/personnel_form_xiaomi.json" -F "files=@samples/personnel_form.txt" http://127.0.0.1:8080/api/v1/extractions
```

服务回 202 和任务 ID。两个文件读成两份文档，规则路由都选中了 `personnel-appointment`（得分 0.88 和 0.75）。用任务 ID 查状态（`curl -s http://127.0.0.1:8080/api/v1/extractions/任务ID`），结束之后任务是 `succeeded`，两份文档的概况（节选）：

```json
{"index": 0, "name": "personnel_form_xiaomi", "status": "succeeded", "routing": {"skill": "personnel-appointment", "method": "rule", "score": 0.88, …}, "summary": {"ok": 22, "unverified": 0, "missing": 4, "needs_review": [], …}}
{"index": 1, "name": "personnel_form", "status": "succeeded", "routing": {"skill": "personnel-appointment", "method": "rule", "score": 0.75, …}, "summary": {"ok": 14, "unverified": 0, "missing": 12, "needs_review": [], …}}
```

Xiaomi-OCR 那份和 PaddleOCR-VL 那份一样是 22 / 0 / 4。取它的结果（`…/extractions/任务ID/documents/0/result`），`姓名` 的记录（文件的 ID 和哈希这里略去）：

```json
{
  "status": "ok",
  "value": "林致远",
  "evidence": "| 姓名 | 林致远 | 性别",
  "chunk": "c1",
  "pages": "1",
  "locator": {
    "file_id": "f_…",
    "file_hash": "sha256:…",
    "origin": "OCR",
    "evidence_regions": [{"page": 1, "box": null, "granularity": "PAGE"}],
    "value_regions": []
  }
}
```

txt 那份（`…/documents/1/result`）的 `姓名`：

```json
{
  "status": "ok",
  "value": "林致远",
  "evidence": "| 姓名 | 林致远 | 性别",
  "chunk": "c1",
  "lines": "3",
  "locator": {
    "file_id": "f_…",
    "file_hash": "sha256:…",
    "origin": "NATIVE",
    "evidence_regions": [{"page": null, "box": null, "line": 3, "line_end": 3, "granularity": "LINE"}],
    "value_regions": []
  }
}
```

两份结果的 `files`（ID、大小和哈希这里略去）：

```json
"files": [{"id": "f_…", "name": "personnel_form_xiaomi.json", "bytes": …, "sha256": "…", "pages": [1, 2]}]
"files": [{"id": "f_…", "name": "personnel_form.txt", "bytes": …, "sha256": "…", "pages": []}]
```

txt 的 `pages` 是空的；每个值的 `locator.file_id`、`file_hash` 照样指向这个文件。

**txt 那份"未找到 12"是假模型的局限，不是读取的问题。** 假模型只会按写死的正则找"| 栏目名 | 值 |"这种表格写法；txt 示例里简历、奖惩情况、家庭成员等是按小节和另一种列数写的，它的规则对不上。真实模型读 txt 的效果还没有测过。

### 第 5 步：在 JSON 请求里给 txt 和格式

JSON 请求里，txt 可以直接把全文写在 `text` 里，不用转 base64；`format` 可以写明这一份是什么格式：

```json
{"skill": "personnel-appointment",
 "documents": [{"name": "文字版任免表", "format": "plain-text",
                "files": [{"name": "form.txt", "text": "干部任免审批表\n\n姓名\t林致远\t…"}]}]}
```

把请求体存成文件，再提交：

```
curl -s -H "Content-Type: application/json" --data-binary "@请求体文件" http://127.0.0.1:8080/api/v1/extractions
```

实际提交之后任务是 `succeeded`，文档名是 `文字版任免表`，和上传文件时一样是 14 项通过、12 项未找到。

`format` 能写 `auto`、`paddle-ocr-vl-json`、`xiaomi-ocr-json`、`plain-text`，不写就是自动判断。写了的话，内容不是这种格式就回 400，不会悄悄按别的格式读：

```json
{"error":{"code":"bad_request","message":"指定的格式是 xiaomi-ocr-json，但文档 form 的内容是 plain-text。改成对的格式，或者不指定，让程序自己判断"}}
```

### 第 6 步：在 Java 代码里调用

```java
DocumentLoader loader = new DocumentLoader(List.of(
        new PaddleOcrVlJsonReader(), new XiaomiOcrJsonReader(), new PlainTextReader()));
List<Document> docs = loader.load(Path.of("samples/personnel_form_xiaomi.json"));
docs.get(0).report().reader();   // "xiaomi-ocr-json"
```

内容已经在内存里时：

```java
Document a = new XiaomiOcrJsonReader().fromResult(json, "文档名", "来源说明");   // json 是服务返回的那个对象
Document b = new PlainTextReader().fromText(text, "文档名", "来源说明");
```

在 Spring 管理的类里直接注入 `DocumentLoader` 或 `DocumentReadService`，三个读取器已经装配好了。

## 结果怎么看

### Xiaomi-OCR 要留意的三件事

1. **出处只到页。** `granularity` 是 `PAGE`，`box` 是 `null`，结果里没有 `bbox`。跨页拼起来的表格仍然分得清每一行在哪一页（示例里 `姓名` 在第 1 页，家庭成员在第 2 页）。
2. **一格多行的内容连成一片，而且程序查不出来。** 示例里 `简历` 的值是五段经历连在一起的一行，状态是 `ok`：程序核对的是"值是不是原文"，它确实是原文。各段的起止时间对不对得上，要人看。真实样例里更糟，时间和内容被拆成了两格各自连成一串（方案 7.11）。**简历、年度考核结果这类栏目，用 Xiaomi-OCR 的结果时必须人工复核。**
3. **两页的表格可能被拼错。** 没有框可以比宽度，判断只靠"上一页以表格结尾、下一页以表格开头、列数相同"。拼了会在 `warnings` 里说，看到这句话时核对一下是不是同一张表。列数不同就不拼：真实样例里两页分别是 7 列和 6 列，读出来是两张表。

### Xiaomi-OCR 的 `warnings`

| 提示 | 含义 | 要不要管 |
|---|---|---|
| `Xiaomi-OCR 的这种输出没有坐标，出处只能给到页` | 每次都有 | 知道就行 |
| `第 N 页末尾和第 M 页开头的表格列数相同，已拼成一张` | 两页的表被当成同一张 | 核对是不是同一张表 |
| `开头的一行没有标题标记，已按规则当作文档标题：…` | 第一行短、不以标点结尾，被当成了标题 | 看引出来的那句话是不是标题 |
| `第 N 页识别有问题：状态 …` | 这一页的 `status` 不是 `success`，或者带着 `error` | 这一页的内容不可信，重新识别 |
| `第 N 页的识别被长度上限截断了` | `finishReason` 是 `length` | 这一页的内容不全，重新识别 |
| `第 N 页没有内容` | `content` 和 `rawText` 都是空的 | 确认原件这一页是不是空白 |
| `识别结果声明有 N 页，实际给出了 M 页` | `totalPages` 和 `pages` 的个数对不上 | 缺页了，重新识别 |

每页用的是 `content`（表格是 HTML）；它是空的时候用 `rawText`（表格是 OTSL）。一个文件是一份文档，文档名是文件名去掉 `.json`。

### txt 是怎么认出结构的

纯文本没有版面信息，下面这些都是按规则猜的：

| 结构 | 规则 |
|---|---|
| 段落 | 空行分段 |
| 文档标题 | `# ` 开头的一行；或者文件开头单独的一小行（不超过 60 个字、不以标点结尾、后面还有内容） |
| 标题 | `##` 到 `######` 开头的；或者按编号认：`第一章`、`第一节`、`一、`、`（一）`、`1.`、`1.1`、`Chapter 1`。要单独成行、不超过 40 个字、不以标点结尾，而且上一行是一句写完了的话 |
| 表格 | 连续两行以上都带竖线 `|`，或者都带制表符；`<table>…</table>` 也认 |
| 其余 | 正文 |

几种容易看错的情况，都是有意这样处理的：

- **紧挨着的几行同一种编号**（`1. 身份证` / `2. 户口本` / `3. 学历证书`）是列举，不当标题。
- **`（1）`、`1）`** 不当标题，多半是列举。
- **以冒号、句号结尾的编号行**（`一、任免事项如下：`）不当标题。
- **硬换行断出来的半句话**以数字开头时（上一行没有以句号等结尾）不当标题。
- **只有一行带竖线或制表符**不算表格。

**标题猜错了只影响章节路径（块的 `path`、切片的 `section`），不会丢字。** 读得不对时，最省事的办法是在 txt 里给标题加上 `#`，那样就不用猜了。

编码自己判断：UTF-8（带不带 BOM 都行）、带 BOM 的 UTF-16、GB18030（包括 GBK）。不是 UTF-8 时 `warnings` 里会写 `文件不是 UTF-8，按 GB18030 读的`，看到这句话而内容是乱码，说明猜错了，把文件另存为 UTF-8。

一个 txt 是一份文档，文档名是文件名去掉 `.txt`。

### txt 的出处是行号

| 位置 | 样子 |
|---|---|
| `POST /api/v1/documents` 每个块的 `regions` | `{"page": null, "box": null, "line": 3, "line_end": 10, "granularity": "LINE"}` |
| `POST /api/v1/documents` 表格的 `table.row_lines` | 每一行在文件的第几行，例如 `[3, 4, 5, 6, 7, 8, 9, 10]` |
| 抽取结果里给人看的 | `"lines": "3"` 或 `"lines": "13-17"`，没有 `pages` 和 `bbox` |
| 抽取结果的 `locator.evidence_regions` | `{"page": null, "box": null, "line": 3, "line_end": 3, "granularity": "LINE"}` |

行号从 1 开始，数的是文件里的物理行，空行也算。证据落在表格的某一行上时给这一行的行号；落在一段文字上时给这一段占的那几行，不细到段里的某一行。

`origin` 是 `NATIVE`，意思是文字是文件里原本就有的。**如果这个 txt 是别的工具从扫描件识别出来再存成的，平台无从知道，`NATIVE` 就偏乐观了**，这种文件里的金额、证件号仍然要按识别结果对待。

## 常见问题

读不了的文件都是当场回 400，`error.message` 里是原因：

| 现象 | 原因和处理 |
|---|---|
| `文件 x.json：认不出这个输入的格式（不是 PaddleOCR-VL 的识别结果：找不到 parsing_res_list；不是 Xiaomi-OCR 的识别结果：找不到 pages[].content）` | 这个 `.json` 两个读取器都不认。确认它是识别服务返回的原样内容，没有被别的程序改过结构 |
| `文件 x.md 的扩展名不是 .json 或 .txt。现在能读的是 PaddleOCR-VL、Xiaomi-OCR 的识别结果（.json）和纯文本（.txt）` | 上传的文件名要带对的扩展名。`.md` 现在不读，内容是纯文本的话把扩展名改成 `.txt`。JSON 请求里没写文件名时，`text` 给的当 `.txt`，其余当 `.json` |
| `x.txt 不是文本文件：里面有 0 字节` | 一个二进制文件（PDF、Word）被改成了 `.txt`。它们现在还读不了 |
| `文件 x.txt 是空的` | 文件里一个字节都没有 |
| `文件里没有文字: x.txt` | txt 里只有空格和空行 |
| `指定的格式是 …，但文档 … 的内容是 …。改成对的格式，或者不指定，让程序自己判断` | `format` 写的和内容对不上。改成对的，或者不写 |

读出来了但不对劲的：

| 现象 | 原因和处理 |
|---|---|
| txt 读出来是乱码 | 编码猜错了，见上面"编码自己判断"。另存为 UTF-8 |
| txt 里的表格没认出来，成了正文 | 列之间用的是空格。只认竖线和制表符；用空格对齐的表格分不出列在哪 |
| txt 里的标题没认出来 | 对照上面的规则逐条看。最常见的是标题后面带了冒号，或者上一行没有以句号结尾。给标题加上 `#` 最省事 |
| Xiaomi-OCR 两页的表格没有拼成一张 | 两页的列数不一样，或者中间隔着文字。这是引擎识别出的结构，读取器不强行拼 |
| Xiaomi-OCR 的结果里没有 `bbox` | 这种输出没有坐标。需要坐标时用 PaddleOCR-VL 的结果 |
| 同一份文档，Xiaomi-OCR 和 PaddleOCR-VL 抽出来的值标点不一样 | Xiaomi-OCR 把全角标点识别成了半角。值照原文给，不做改写 |
