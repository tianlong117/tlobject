---
name: tlbook
description: >-
  通用翻译出书工具。三步把英文（或其他语言）Word 原稿变成可交付的中文/中英对照 Word 成品：extract 按文档顺序导出段落，merge 合并 PDF/OCR 遗留的硬折行，export 按已验证的中文排版规格渲染 docx（宋体小四、1.5 倍行距、首行缩进 2 字符，对照版英文 Times New Roman 深灰）。无任何硬编码文件名、段号、书名。用法：python tlbook.py extract|merge|export [选项]。
  通过 tlbook 工具调用，script_path 为 'tlbook.py'。
trigger: >-
  用户要求把一本书、一章、一篇前言或附录的 Word 原稿翻译成中文并出书；要求生成纯中文版或中英对照版 docx；要求先清洗段落（合并硬折行、去断词）再排版；要求按固定中文排版规格（宋体小四/1.5 倍行距/首行缩进 2 字符/黑体标题）交付 Word 成品。
---

# tlbook 通用翻译出书工具

脚本位置：`<skill_dir>/scripts/tlbook.py`（Python 3.13 + python-docx 1.1.2，无其它第三方依赖）

三个子命令：`extract` -> `merge` -> `export`。

## 输出协议（判断成败靠这个）

每个子命令结束时 stdout 输出且仅输出一行结构化结果：

- 成功：`OK <子命令> key=val key=val ...`，退出码 0
- 失败：`FAIL <子命令> <中文原因>`，退出码非零（1 = 业务/参数错误，2 = 缺依赖，3 = 未知异常）

例：

```
OK extract paras=2295 blank=0 bytes=631199 tables=0 out=D:\...\parts.txt
OK merge paras_in=2295 paras_out=2013 merged=282 blank=0 r1=194 r1b=8 r2=0 r3=80 guarded=59 scope=全文 out=... log=...
OK export mode=zh out=D:\...\书.docx paras=2015 src_paras=2013 zh_chars=502093 blanks=0 bytes=301223
```

调用方只需匹配行首 `OK` / `FAIL`。

## 数据格式

所有中间文件都是 UTF-8 + LF 的纯文本，每行：

```
序号<TAB>文本
```

- 序号从 1 开始，按文档顺序连续
- 空段落输出为 `序号<TAB>`（只有序号和制表符）
- 读取时忽略空行与 `#` 开头的注释行

## 子命令一：extract

把 docx 按文档顺序导出为段落文本，保留空段落。

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `--src` | 是 | 输入 docx 路径（`.doc` 需先另存为 `.docx`） |
| `--out` | 是 | 输出文本路径；同名文件已存在时自动改名为 `_1`、`_2` |

行为要点：用 python-docx 的 `doc.paragraphs` 按文档顺序导出；文本中的 `\r\n`、`\r`、`\n`、`\t` 一律替换为单个空格。返回字段 `paras`（段落数）、`blank`（空段落数）、`bytes`、`tables`、`out`。

```
python tlbook.py extract --src 原文.docx --out parts.txt
```

## 子命令二：merge

合并被硬折行拆断的段落。规则按顺序判断，命中即合并并继续吃下一段：

| 规则 | 条件 | 处理 |
| --- | --- | --- |
| R0 | 任一段为空/纯空格 | 不合并（空行是分段标记） |
| R2 断词 | 当前段以连字符结尾且下段首字母小写 | 去掉连字符直接拼接 |
| R1 硬折行 | 当前段不以句末标点结尾且下段首字母小写（跳过前置引号/破折号/括号后判首字母，记作 R1b） | 补一个空格拼接 |
| R3 短行续行 | 当前段不以句末标点结尾、下段大写开头、当前段长度 < 45、当前段末尾无标点 | 若不是标签行则补空格拼接 |
| 护栏 | R3 候选是标签行：`Figure N` 开头 / 含 18xx·19xx·20xx 年份 / 不超过 3 个词且无标点的短行 | 不合并，记入日志 `GUARD-skip` |
| 其余 | — | 不合并 |

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `--src` | 是 | 输入段落文本 |
| `--out` | 是 | 输出段落文本；首行写一行 `#` 统计注释 |
| `--log` | 否 | 合并明细日志路径；每处合并一行「起始段号 / 被并入段号 / 规则 / 合并后前 80 字符」 |
| `--merge-start` | 否 | 只在段号 >= 此值处合并，默认不限 |
| `--merge-end` | 否 | 只在段号 <= 此值处合并，默认不限 |
| `--anchors` | 否 | 结构锚点段号，逗号分隔（如 `78,149,315`）；锚点段不吞并下一段、也不被上一段并入。默认空 = 不启用锚点保护 |

默认行为：**全文所有段落都尝试合并，不加锚点**。返回字段 `paras_in`、`paras_out`、`merged`（合并掉的折行数）、`blank`、`r1`、`r1b`、`r2`、`r3`、`guarded`、`scope`、`out`、`log`。

```
python tlbook.py merge --src parts.txt --out merged.txt --log merge.log
python tlbook.py merge --src parts.txt --out merged.txt --log merge.log \
       --merge-start 149 --merge-end 4426 --anchors 78,149,315,4427
```

## 子命令三：export

把段落文本渲染成 Word 文档。

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `--src` | 是 | 段落文本（英文原文；`--mode zh` 时即待排版正文） |
| `--src-zh` | bilingual 必填 | 中文译文段落文本，段数必须与 `--src` 完全一致 |
| `--out` | 是 | 输出 docx 路径；同名文件已存在时自动改名为 `_1`、`_2` |
| `--mode` | 否 | `zh` 纯中文（默认）/ `bilingual` 中英对照 |
| `--title` | 否 | 主标题（书名/章名），默认取源文件名 |
| `--title-level` | 否 | 主标题字号磅值，默认 16（三号） |
| `--title-font` | 否 | 主标题字体，默认 `宋体`，可传 `黑体` |
| `--blank-between` | 否 | 对照版每组（英文+中文）后是否插一个空段落，`1` 默认 / `0` 不插 |
| `--page-break-after` | 否 | 在指定段号后插入分页符，逗号分隔可传多个，如 `17,40` |
| `--stamp-right` | 否 | 把源文件最后一段作为落款：右对齐、不缩进（对照版英文与中文两段都右对齐） |
| `--skip-first` | 否 | 跳过源文件前 N 段不渲染（中英两源都跳过同样段数），默认 `0`；用于源文件首段即标题、已由 `--title` 承担时避免标题重复 |
| `--en-size` | 否 | 对照版英文字号磅值，默认 `10.5`（五号） |

排版规格（固定，已在真实书稿上验证）：

- 主标题：居中、黑体、加粗、字号由 `--title-level` 指定、段前段后 0；标题下空一行
- 正文：两端对齐、1.5 倍行距、段前段后 0、首行缩进 2 字符、宋体小四（12pt）
- 中英混排字体：`eastAsia` 用中文字体（宋体/黑体），`ascii`/`hAnsi`/`cs` 用 Times New Roman
- 对照版：每组先英文（Times New Roman 字号由 `--en-size` 指定，默认 10.5pt，深灰 RGB 404040）再中文（宋体 12pt，黑色），默认每组后插一个空行
- Normal 样式同步设置为宋体小四、1.5 倍行距、段前段后 0

```
python tlbook.py export --src merged.txt --out 成品_中文版.docx --mode zh --title 书名
python tlbook.py export --src merged.txt --src-zh merged_zh.txt --out 成品_对照版.docx \
       --mode bilingual --title 书名 --page-break-after 17 --stamp-right
```

返回字段：`mode`、`out`、`paras`（成品段落数）、`src_paras`（源段落数）、`zh_chars`（非空白字符数）、`blanks`（插入的空段数）、`bytes`。

## 典型工作流

```bat
REM 1. 导出原稿段落
python tools\tlbook\tlbook.py extract --src 原文.docx --out parts.txt

REM 2. 合并硬折行（先不带锚点跑一遍，看日志；封面/目录/诗句区误合时再加区间和锚点）
python tools\tlbook\tlbook.py merge --src parts.txt --out merged.txt --log merge.log

REM 3. 按 merged.txt 逐段翻译，产出与 merged.txt 段数完全一致的 zh.txt（同「序号<TAB>文本」格式）

REM 4a. 纯中文版
python tools\tlbook\tlbook.py export --src zh.txt --out 成品_中文版.docx --mode zh --title 书名

REM 4b. 中英对照版
python tools\tlbook\tlbook.py export --src merged.txt --src-zh zh.txt --out 成品_对照版.docx --mode bilingual --title 书名
```

约定：**翻译在 merge 之后做**，译文与 merged.txt 一一对应，这样两侧段数天然相等。

## 常见问题

**Q: merge 之后段落数不对，怀疑误合或漏合怎么办？**
看 `--log` 指定的日志。每处合并一行「起始段号 / 被并入段号 / 规则 / 合并后前 80 字符」，`GUARD-skip:` 开头的是被护栏拦下的标签行。合并后段数应满足：`paras_in - merged == paras_out`（含空行段）。漏合通常是：当前段以句末标点结尾、下一段大写开头且当前段 >= 45 字符、或中间夹了空行。误合通常是封面、目录、版权页、诗句区这类短行密集区。

**Q: 书名页/版权页/目录被合并错了怎么办？**
用 `--merge-start` / `--merge-end` 把合并区限定在正文（先仅 merge 前段看序号，或用 extract 出来的原文核对段号），再用 `--anchors` 列出章标题、Notes、Index 等骨架段号，防止跨结构合并。

**Q: 中英段落数必须一致吗？**
必须。bilingual 模式逐段交替（英文段 + 中文段），段数不等会直接 `FAIL export 中英段落数不一致...`。修正方式：回到 zh.txt，按 merged.txt 的段号补齐（缺的段落留 `序号<TAB>` 空文本，或补译文），使两侧段号与行数完全对应。

**Q: 空段落怎么处理？**
extract 会把空段落导出为 `序号<TAB>`；merge 遇空行只作为分段标记不合并；export 时源文本里的空段落会输出为空段落，不套正文格式。

**Q: 输出文件已存在会不会被覆盖？**
不会。`--out` 目标已存在时自动改名为 `xxx_1.docx`、`xxx_2.docx`，实际路径以 `OK` 行里的 `out=` 为准。

**Q: 报 「没有权限读写文件（可能被 Word 占用）」怎么办？**
目标 docx 正在 Word 里打开。关闭文件后重跑。

**Q: 报 「源 docx 不存在」／「源文件不是 docx」怎么办？**
检查路径；`.doc` 需要先用 Word 另存为 `.docx`（python-docx 不支持旧格式）。

**Q: 想调整正文字号、字体、缩进？**
当前规格是固定的（已在真实书稿验证），不通过参数开放。改 `tlbook.py` 顶部的字体常量（`BODY_FONT`、`HEAD_FONT`、`EN_FONT`、`BODY_SIZE`、`TITLE_SIZE`、`EN_COLOR`），或按需扩展 `add_body` / `add_en` / `add_zh`。

**Q: 标题字号想用四号？**
`--title-level 14`。
