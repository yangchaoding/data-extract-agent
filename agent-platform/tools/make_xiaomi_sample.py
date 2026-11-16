"""生成 Xiaomi-OCR 格式的示例数据：samples/personnel_form_xiaomi.json。

做法是把 PaddleOCR-VL 格式的那份示例（samples/personnel_form_1.6.json，一份虚构的两页干部任免审批表）
按 Xiaomi-OCR 的输出方式改写一遍。两个引擎在真实样例上的差别见方案 7.11，这里照着做：

  - 每页一段文字，没有版面块，没有坐标；
  - 表格给两份：content 里是 HTML，rawText 里是 OTSL；
  - 单元格里的换行丢失（PaddleOCR-VL 里写成字面的 \\n，这里直接没有了）；
  - 全角的括号、冒号、逗号变成半角；
  - 页面尺寸是 1240×1754（PaddleOCR-VL 是 1191×1684，两边按不同的分辨率渲染）。

真实返回里每页还有一项 upstream（模型服务的原始响应），读取时不用，这里省去了。

用法（任意 Python 3，在哪个目录下执行都行；下面是在项目目录下的写法）：

    python tools/make_xiaomi_sample.py
"""

from __future__ import annotations

import json
import re
from html.parser import HTMLParser
from pathlib import Path

HERE = Path(__file__).resolve().parents[1]
SOURCE = HERE / "samples" / "personnel_form_1.6.json"
TARGET = HERE / "samples" / "personnel_form_xiaomi.json"

# 全角标点 → 半角。真实样例里看到的就是这几个
HALF_WIDTH = str.maketrans({"（": "(", "）": ")", "：": ":", "，": ","})


class _Cells(HTMLParser):
    """把 HTML 表格读成一行一行的单元格：(文字, rowspan, colspan)。"""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.rows: list[list[tuple[str, int, int]]] = []
        self._cell: list[str] | None = None
        self._span = (1, 1)

    def handle_starttag(self, tag, attrs):
        if tag == "tr":
            self.rows.append([])
        elif tag in ("td", "th"):
            a = dict(attrs)
            self._cell, self._span = [], (int(a.get("rowspan") or 1), int(a.get("colspan") or 1))

    def handle_endtag(self, tag):
        if tag in ("td", "th") and self._cell is not None:
            self.rows[-1].append(("".join(self._cell), *self._span))
            self._cell = None

    def handle_data(self, data):
        if self._cell is not None:
            self._cell.append(data)


def to_otsl(html: str) -> str:
    """HTML 表格 → OTSL：fcel 有内容，ecel 空，lcel 和左边合并，ucel 和上面合并，nl 换行。"""
    parser = _Cells()
    parser.feed(html)
    grid: list[dict[int, str]] = [dict() for _ in parser.rows]
    for r, row in enumerate(parser.rows):
        c = 0
        for text, rowspan, colspan in row:
            while c in grid[r]:
                c += 1
            for dr in range(rowspan):
                for dc in range(colspan):
                    if r + dr < len(grid):
                        if dr == 0 and dc == 0:
                            grid[r][c] = f"<fcel>{text}" if text else "<ecel>"
                        else:
                            grid[r + dr][c + dc] = "<lcel>" if dc else "<ucel>"
            c += colspan
    return "".join("".join(row[c] for c in sorted(row)) + "<nl>" for row in grid)


def convert(content: str) -> str:
    """一个块的内容改成 Xiaomi-OCR 的写法：换行丢掉，标点变半角。"""
    return content.replace("\\n", "").translate(HALF_WIDTH)


def main() -> None:
    responses = json.loads(SOURCE.read_text(encoding="utf-8"))
    pages = []
    for number, response in enumerate(responses, start=1):
        blocks = response["result"]["layoutParsingResults"][0]["prunedResult"]["parsing_res_list"]
        contents, raws = [], []
        for block in blocks:
            text = convert(block["block_content"])
            if block["block_label"] == "table":
                contents.append(text)
                raws.append(to_otsl(text))
            else:
                contents.append(text)
                raws.append(text)
        # 真实样例里：标题和表格之间隔着四个换行；以表格开头的页前面有两个换行
        content = "\n\n\n\n".join(contents) if blocks[0]["block_label"] != "table" else "\n\n" + "\n\n".join(contents)
        prompt, completion = 2217, len(re.sub(r"\s", "", content)) // 2
        pages.append({
            "pageNumber": number,
            "width": 1240,
            "height": 1754,
            "status": "success",
            "rawText": "\n\n".join(raws),
            "content": content,
            "extracted": None,
            "finishReason": "stop",
            "usage": {"prompt_tokens": prompt, "total_tokens": prompt + completion, "completion_tokens": completion,
                      "prompt_tokens_details": None},
            "warnings": [],
            "error": "",
            "elapsedMs": 2000 + 100 * number,
        })
    result = {
        "fileName": "personnel_form.pdf",
        "task": "document",
        "model": "xiaomi-ocr-0",
        "status": "success",
        "totalPages": len(pages),
        "pages": pages,
        "markdown": "\n\n".join(f"<!-- page {p['pageNumber']} -->\n\n{p['content']}" for p in pages),
        "elapsedMs": sum(p["elapsedMs"] for p in pages),
    }
    TARGET.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
    print("写到", TARGET)


if __name__ == "__main__":
    main()
