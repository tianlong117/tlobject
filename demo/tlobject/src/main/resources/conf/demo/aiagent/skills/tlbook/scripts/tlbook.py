# -*- coding: utf-8 -*-
"""tlbook：通用翻译出书工具（导出段落 / 合并硬折行 / 生成 Word 文档）。

三个子命令：
  extract  把 docx 按文档顺序导出为「序号<TAB>文本」，含空段落
  merge    合并被硬折行拆断的段落（R0/R1/R2/R3 + 标签行护栏）
  export   把「序号<TAB>文本」渲染成 Word 文档（纯中文 / 中英对照）

本工具是此前赛斯书一次性脚本的通用化重构，无任何硬编码文件名、段号或书名：
合并区间与结构锚点全部由命令行参数给出，默认对全文所有段落尝试合并。

每个子命令结束时在 stdout 输出一行结构化结果供自动化判断成败：
  成功  OK <子命令> key=val key=val ...
  失败  FAIL <子命令> <中文原因>      并以非零码退出
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

# ---------------------------------------------------------------- 依赖检查
try:
    from docx import Document
    from docx.enum.text import WD_ALIGN_PARAGRAPH, WD_BREAK
    from docx.oxml.ns import qn
    from docx.shared import Pt, RGBColor
except ImportError:  # pragma: no cover
    sys.stdout.write(
        "FAIL 启动 缺少依赖 python-docx，请先执行：python -m pip install python-docx\n"
    )
    raise SystemExit(2)

PROG = "tlbook"

# ---------------------------------------------------------------- 排版常量
BODY_FONT = "宋体"
HEAD_FONT = "黑体"
EN_FONT = "Times New Roman"
BODY_SIZE = Pt(12)   # 小四
TITLE_SIZE = Pt(16)  # 三号
SUB_SIZE = Pt(14)    # 四号
EN_SIZE = Pt(10.5)                     # 对照版英文五号（可 --en-size 覆盖）
EN_COLOR = RGBColor(0x40, 0x40, 0x40)  # 对照版英文深灰
ZH_COLOR = RGBColor(0x00, 0x00, 0x00)  # 中文黑色
TITLE_FONT = "宋体"                    # 主标题字体（可 --title-font 覆盖）
TITLE_COLOR = RGBColor(0x00, 0x00, 0x00)  # 主标题显式黑色

# ---------------------------------------------------------------- 合并规则常量
SENT_END = set('.!?"\'”’)')                       # 句末标点
TRAIL_PUNCT = SENT_END | set(',;:-—–_/([{/…*')     # 末尾"有标点"
LEAD_PUNCT = set('“”‘’"\'([{—–-«‹/')              # 前置引号类符号（R1 宽松判断用）
PUNCT_ANY = TRAIL_PUNCT | LEAD_PUNCT | set('.,;:!?…')
YEAR_RE = re.compile(r"\b(1[89]|20)\d\d\b")
FIGURE_RE = re.compile(r"^\s*Figure\s*\d")

LINE_RE = re.compile(r"^(\d+)\t(.*)$")
# 短行续行的长度阈值（沿用已验证的取值）
SHORT_LINE_LIMIT = 45


class ToolError(Exception):
    """业务错误：抛出后统一转成 FAIL 行 + 非零退出码。"""


# ================================================================ 通用工具
def emit_ok(cmd: str, **kv) -> None:
    """成功协议行：OK <子命令> key=val key=val ..."""
    parts = [f"OK {cmd}"]
    for k, v in kv.items():
        s = str(v)
        if not s or any(ch.isspace() for ch in s):
            s = '"' + s.replace('"', "'") + '"'
        parts.append(f"{k}={s}")
    print(" ".join(parts))


def emit_fail(cmd: str, reason: str, code: int = 1) -> None:
    """失败协议行：FAIL <子命令> <原因>，并退出非零码。"""
    reason = " ".join(str(reason).split())
    print(f"FAIL {cmd} {reason}")
    raise SystemExit(code)


def unique_path(path: Path) -> Path:
    """同名文件已存在时自动追加 _1/_2... 不覆盖已有产物。"""
    if not path.exists():
        return path
    stem, suffix = path.stem, path.suffix
    k = 1
    while True:
        cand = path.with_name(f"{stem}_{k}{suffix}")
        if not cand.exists():
            return cand
        k += 1


def read_tsv(path: Path) -> list[tuple[int, str]]:
    """读「序号<TAB>文本」。忽略空行与 # 注释行；缺序号的行容错按位置编号。"""
    if not path.exists():
        raise ToolError(f"输入文件不存在：{path}")
    try:
        raw = path.read_text(encoding="utf-8", errors="strict").splitlines()
    except UnicodeDecodeError:
        raise ToolError(f"输入文件不是 UTF-8 编码，无法解析：{path}")
    out: list[tuple[int, str]] = []
    for idx, line in enumerate(raw, 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        m = LINE_RE.match(line)
        if m:
            out.append((int(m.group(1)), m.group(2)))
        else:
            head = line.strip()
            if head.isdigit():
                out.append((int(head), ""))
            else:
                out.append((len(out) + 1, line))
    if not out:
        raise ToolError(f"输入文件里没有任何「序号<TAB>文本」数据行：{path}")
    return out


def write_tsv(path: Path, rows: list[tuple[int, str]], header: str | None = None) -> int:
    """写「序号<TAB>文本」，UTF-8 + LF。返回字节数。"""
    path.parent.mkdir(parents=True, exist_ok=True)
    lines: list[str] = []
    if header:
        lines.append("# " + header)
    for n, t in rows:
        lines.append(f"{n}\t{t}")
    data = "\n".join(lines) + "\n"
    path.write_text(data, encoding="utf-8", newline="\n")
    return path.stat().st_size


def count_chars(rows: list[tuple[int, str]]) -> int:
    """统计非空白字符数（中文排版用）。"""
    return sum(1 for _, t in rows for ch in t if not ch.isspace())


def parse_int_list(text: str, opt_name: str) -> set[int]:
    """解析「1,2,3」形式的段号列表。"""
    res: set[int] = set()
    for piece in text.replace("，", ",").split(","):
        piece = piece.strip()
        if not piece:
            continue
        if not piece.lstrip("-").isdigit():
            raise ToolError(f"参数 {opt_name} 含非法段号：{piece}（只接受十进制整数）")
        res.add(int(piece))
    return res


# ================================================================ 合并判定辅助
def is_blank(text: str) -> bool:
    return text.strip() == ""


def ends_sentence(text: str) -> bool:
    s = text.rstrip()
    return bool(s) and s[-1] in SENT_END


def ends_hyphen(text: str) -> bool:
    return text.rstrip().endswith("-")


def tail_has_punct(text: str) -> bool:
    s = text.rstrip()
    return bool(s) and s[-1] in TRAIL_PUNCT


def first_char(text: str) -> str:
    s = text.strip()
    return s[0] if s else ""


def starts_lower(text: str) -> bool:
    c = first_char(text)
    return c.isalpha() and c.islower()


def starts_upper(text: str) -> bool:
    c = first_char(text)
    return c.isalpha() and c.isupper()


def starts_lower_loose(text: str) -> bool:
    """跳过前置引号/破折号/括号后，首个字母是否为小写（R1 宽松判断）。"""
    s = text.strip()
    k = 0
    while k < len(s) and s[k] in LEAD_PUNCT:
        k += 1
    return k < len(s) and s[k].isalpha() and s[k].islower()


def label_line_reason(text: str) -> str | None:
    """R3 护栏：识别独立标签行（图注 / 落款日期 / 纯人名短标签）。返回原因或 None。"""
    s = text.strip()
    if not s:
        return None
    if FIGURE_RE.match(s):
        return "figure-caption"
    if YEAR_RE.search(s):
        return "date-line"
    words = s.split()
    if len(words) <= 3 and len(s) < 25 and not any(ch in PUNCT_ANY for ch in s):
        return "short-label"
    return None


def merge_paragraphs(
    paras: list[tuple[int, str]],
    merge_start: int | None = None,
    merge_end: int | None = None,
    anchors: set[int] | None = None,
) -> dict:
    """合并硬折行。返回统计与分组结果。

    区间按「序号」判断（merge_start/merge_end 为 None 表示该侧不设限）。
    锚点为空集合时不启用锚点保护。
    """
    anchors = anchors or set()

    def in_range(n: int) -> bool:
        if merge_start is not None and n < merge_start:
            return False
        if merge_end is not None and n > merge_end:
            return False
        return True

    groups: list[dict] = []
    guarded: list[tuple[int, int, str, str]] = []
    blank_blocked: list[tuple[int, int]] = []
    rules = {"R1-lower": 0, "R1b-lower-quoted": 0, "R2-hyphen": 0, "R3-short-upper": 0}
    skipped_out_of_range = 0

    i, total = 0, len(paras)
    while i < total:
        num, text = paras[i]
        group = {"start": num, "nums": [num], "text": text, "kinds": []}

        while True:
            j = i + 1
            if j >= total:
                break
            nnum, ntext = paras[j]

            # R0：空行/纯空格是分段标记，既不合并也不被吞并
            if is_blank(ntext) or is_blank(group["text"]):
                break
            # 只在合并区间内合并（区间外逐段保留）
            if not (in_range(num) and in_range(nnum)):
                if in_range(num) or in_range(nnum):
                    skipped_out_of_range += 1
                break
            # 结构锚点保护：锚点段不吞并下一段，也不被上一段并入
            if anchors and (num in anchors or nnum in anchors):
                break

            cur_text = group["text"]
            next_lower = starts_lower(ntext) or starts_lower_loose(ntext)

            # R2 断词：当前段以连字符结尾且下一段首字母小写 -> 去连字符直接拼接
            if ends_hyphen(cur_text) and next_lower:
                group["text"] = cur_text.rstrip()[:-1] + ntext.lstrip()
                group["kinds"].append("R2-hyphen")
                group["nums"].append(nnum)
                i = j
                continue

            # R1 硬折行：当前段不以句末标点结尾且下一段首字母小写 -> 补空格拼接
            if not ends_sentence(cur_text) and next_lower:
                kind = "R1-lower" if starts_lower(ntext) else "R1b-lower-quoted"
                group["text"] = cur_text.rstrip() + " " + ntext.lstrip()
                group["kinds"].append(kind)
                group["nums"].append(nnum)
                i = j
                continue

            # R3 短行续行：短、末尾无标点、下一段大写开头，且当前段不是标签行
            if (
                not ends_sentence(cur_text)
                and starts_upper(ntext)
                and len(cur_text.rstrip()) < SHORT_LINE_LIMIT
                and not tail_has_punct(cur_text)
            ):
                reason = label_line_reason(cur_text)
                if reason:
                    guarded.append((group["start"], nnum, reason, cur_text.strip()[:60]))
                else:
                    group["text"] = cur_text.rstrip() + " " + ntext.lstrip()
                    group["kinds"].append("R3-short-upper")
                    group["nums"].append(nnum)
                    i = j
                    continue

            if not ends_sentence(cur_text) and not next_lower:
                blank_blocked.append((group["nums"][-1], nnum))
            break

        for k in group["kinds"]:
            rules[k] += 1
        groups.append(group)
        i += 1

    absorbed = sum(len(g["nums"]) - 1 for g in groups)
    return {
        "groups": groups,
        "guarded": guarded,
        "skipped": blank_blocked,
        "rules": rules,
        "absorbed": absorbed,
        "out_of_range_edges": skipped_out_of_range,
        "blank_count": sum(1 for _, t in paras if is_blank(t)),
    }


# ================================================================ 子命令 extract
def cmd_extract(args: argparse.Namespace) -> None:
    src = Path(args.src).expanduser()
    out = Path(args.out).expanduser()
    if not src.exists():
        raise ToolError(f"源 docx 不存在：{src}")
    if src.suffix.lower() not in (".docx", ".docm"):
        raise ToolError(f"源文件不是 docx：{src}（.doc 请先用 Word 另存为 .docx）")

    doc = Document(str(src))
    paras = doc.paragraphs
    rows: list[tuple[int, str]] = []
    blank = 0
    for i, p in enumerate(paras, start=1):
        # 只替换真正的换行/制表符，其余文本原样保留
        t = (
            p.text.replace("\r\n", " ")
            .replace("\r", " ")
            .replace("\n", " ")
            .replace("\t", " ")
        )
        if not t.strip():
            blank += 1
        rows.append((i, t))

    target = unique_path(out)
    size = write_tsv(target, rows)
    emit_ok(
        "extract",
        paras=len(rows),
        blank=blank,
        bytes=size,
        tables=len(doc.tables),
        out=str(target),
    )


# ================================================================ 子命令 merge
def cmd_merge(args: argparse.Namespace) -> None:
    src = Path(args.src).expanduser()
    out = Path(args.out).expanduser()
    log = Path(args.log).expanduser() if args.log else None

    if args.merge_start is not None and args.merge_start <= 0:
        raise ToolError("--merge-start 必须是正整数（段号从 1 开始）")
    if args.merge_end is not None and args.merge_end <= 0:
        raise ToolError("--merge-end 必须是正整数（段号从 1 开始）")
    if (
        args.merge_start is not None
        and args.merge_end is not None
        and args.merge_start > args.merge_end
    ):
        raise ToolError(
            f"--merge-start({args.merge_start}) 不能大于 --merge-end({args.merge_end})"
        )
    anchors = parse_int_list(args.anchors, "--anchors") if args.anchors else set()

    paras = read_tsv(src)
    res = merge_paragraphs(paras, args.merge_start, args.merge_end, anchors)
    groups = res["groups"]

    scope = "全文"
    if args.merge_start is not None or args.merge_end is not None:
        lo = args.merge_start if args.merge_start is not None else 1
        hi = args.merge_end if args.merge_end is not None else paras[-1][0]
        scope = f"{lo}-{hi}"

    rows_out = [(k, g["text"]) for k, g in enumerate(groups, 1)]
    header = (
        f"tlbook merge 源={src.name} 原段数={len(paras)} 空行标记数={res['blank_count']} "
        f"合并掉的折行数={res['absorbed']} 合并后段数={len(groups)} 合并区={scope} "
        f"锚点数={len(anchors)} 格式:新序号<TAB>段落文本"
    )
    target = unique_path(out)
    write_tsv(target, rows_out, header=header)

    log_target = None
    if log is not None:
        lines = [
            "# tlbook merge 合并明细",
            f"# 源文件={src}",
            f"# 原段数={len(paras)} 空行标记数={res['blank_count']} "
            f"合并掉的折行数={res['absorbed']} 合并后段数={len(groups)} "
            f"合并区={scope} 锚点数={len(anchors)}",
            "# 字段: 起始原段号<TAB>被并入的原段号<TAB>合并规则<TAB>合并后前80字符",
        ]
        merge_cnt = 0
        for g in groups:
            if len(g["nums"]) == 1:
                continue
            merge_cnt += 1
            lines.append(
                "{}\t{}\t{}\t{}".format(
                    g["start"],
                    ",".join(str(x) for x in g["nums"][1:]),
                    "+".join(g["kinds"]),
                    g["text"][:80].replace("\t", " "),
                )
            )
        if res["guarded"]:
            lines.append("")
            lines.append(
                f"# 【R3 保护】以下 {len(res['guarded'])} 处短行判为独立标签行（图注/落款日期/纯人名标签），未合并："
            )
            lines.append("# 起始原段号<TAB>后续段号<TAB>保护原因<TAB>标签行文本")
            for cur, nxt, reason, t in res["guarded"]:
                lines.append(f"{cur}\t{nxt}\tGUARD-skip:{reason}\t{t}")
        log_target = unique_path(log)
        log_target.parent.mkdir(parents=True, exist_ok=True)
        log_target.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")

    r = res["rules"]
    emit_ok(
        "merge",
        paras_in=len(paras),
        paras_out=len(groups),
        merged=res["absorbed"],
        blank=res["blank_count"],
        r1=r["R1-lower"],
        r1b=r["R1b-lower-quoted"],
        r2=r["R2-hyphen"],
        r3=r["R3-short-upper"],
        guarded=len(res["guarded"]),
        scope=scope,
        out=str(target),
        log=(str(log_target) if log_target else "-"),
    )


# ================================================================ 排版辅助
def set_font(run, name, size, bold=False, color=None, en_name=None):
    """设置 run 字体：eastAsia 用中文字体，ascii/hAnsi/cs 用西文字体。"""
    run.font.name = name
    run.font.size = size
    run.font.bold = bold
    run.font.italic = False
    if color is not None:
        run.font.color.rgb = color
    rpr = run._element.get_or_add_rPr()
    rfonts = rpr.find(qn("w:rFonts"))
    if rfonts is None:
        rfonts = rpr.makeelement(qn("w:rFonts"), {})
        rpr.insert(0, rfonts)
    west = en_name or name
    rfonts.set(qn("w:ascii"), west)
    rfonts.set(qn("w:hAnsi"), west)
    rfonts.set(qn("w:eastAsia"), name)
    rfonts.set(qn("w:cs"), west)


def set_first_line_chars(par, chars=2, size=BODY_SIZE):
    """首行缩进按字符数设置（同时写字符数与等效磅值，Word/WPS 表现一致）。"""
    ppr = par._p.get_or_add_pPr()
    ind = ppr.find(qn("w:ind"))
    if ind is None:
        ind = ppr.makeelement(qn("w:ind"), {})
        ppr.append(ind)
    if chars > 0:
        ind.set(qn("w:firstLineChars"), str(int(chars * 100)))
        ind.set(qn("w:firstLine"), str(int(size.pt * chars * 20)))
    else:
        ind.set(qn("w:firstLineChars"), "0")
        ind.set(qn("w:firstLine"), "0")
        ind.set(qn("w:left"), "0")
        ind.set(qn("w:right"), "0")


def style_paragraph(par, align, indent_chars=2, size=BODY_SIZE):
    """统一段落格式：对齐、1.5 倍行距、段前段后 0、首行缩进。"""
    par.alignment = align
    pf = par.paragraph_format
    pf.line_spacing = 1.5
    pf.space_before = Pt(0)
    pf.space_after = Pt(0)
    set_first_line_chars(par, indent_chars, size)


def add_body(doc, text):
    """正文段：两端对齐、1.5 倍行距、首行缩进 2 字符、宋体小四。"""
    p = doc.add_paragraph()
    style_paragraph(p, WD_ALIGN_PARAGRAPH.JUSTIFY, 2, BODY_SIZE)
    set_font(p.add_run(text), BODY_FONT, BODY_SIZE, color=ZH_COLOR, en_name=EN_FONT)
    return p


def add_en(doc, text, size=EN_SIZE):
    """对照版英文段：Times New Roman 五号 深灰，两端对齐，首行缩进 2 字符。"""
    p = doc.add_paragraph()
    style_paragraph(p, WD_ALIGN_PARAGRAPH.JUSTIFY, 2, size)
    set_font(p.add_run(text), EN_FONT, size, color=EN_COLOR)
    return p


def add_zh(doc, text):
    """对照版中文段：宋体小四 黑色，两端对齐，首行缩进 2 字符。"""
    p = doc.add_paragraph()
    style_paragraph(p, WD_ALIGN_PARAGRAPH.JUSTIFY, 2, BODY_SIZE)
    set_font(p.add_run(text), BODY_FONT, BODY_SIZE, color=ZH_COLOR)
    return p


def add_stamp(doc, text, is_en=False, en_size=EN_SIZE):
    """落款段：右对齐、不缩进。"""
    p = doc.add_paragraph()
    style_paragraph(p, WD_ALIGN_PARAGRAPH.RIGHT, 0, BODY_SIZE)
    if is_en:
        set_font(p.add_run(text), EN_FONT, en_size, color=EN_COLOR)
    else:
        set_font(p.add_run(text), BODY_FONT, BODY_SIZE, en_name=EN_FONT)
    return p


def setup_normal_style(doc):
    """Normal 样式：宋体小四、1.5 倍行距、段前段后 0。"""
    st = doc.styles["Normal"]
    st.font.name = BODY_FONT
    st.font.size = BODY_SIZE
    rpr = st.element.rPr
    if rpr is None:
        st.element.get_or_add_rPr()
        rpr = st.element.rPr
    rfonts = rpr.rFonts
    if rfonts is None:
        rfonts = rpr.makeelement(qn("w:rFonts"), {})
        rpr.insert(0, rfonts)
    rfonts.set(qn("w:eastAsia"), BODY_FONT)
    rfonts.set(qn("w:ascii"), EN_FONT)
    rfonts.set(qn("w:hAnsi"), EN_FONT)
    rfonts.set(qn("w:cs"), EN_FONT)
    pf = st.paragraph_format
    pf.line_spacing = 1.5
    pf.space_before = Pt(0)
    pf.space_after = Pt(0)


def add_title(doc, text, title_pt: float, font: str = TITLE_FONT):
    """主标题：居中、宋体加粗、字号可配、显式黑色、段前段后 0。"""
    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    pf = p.paragraph_format
    pf.line_spacing = 1.5
    pf.space_before = Pt(0)
    pf.space_after = Pt(0)
    set_first_line_chars(p, 0, Pt(title_pt))
    set_font(
        p.add_run(text),
        font,
        Pt(title_pt),
        bold=True,
        color=TITLE_COLOR,
        en_name=EN_FONT,
    )
    return p


# ================================================================ 子命令 export
def cmd_export(args: argparse.Namespace) -> None:
    src = Path(args.src).expanduser()
    out = Path(args.out).expanduser()
    mode = args.mode
    if mode not in ("zh", "bilingual"):
        raise ToolError(f"--mode 只能是 zh 或 bilingual，收到：{mode}")
    if args.blank_between not in (0, 1):
        raise ToolError(f"--blank-between 只能是 0 或 1，收到：{args.blank_between}")
    if args.title_level <= 0:
        raise ToolError("--title-level 必须是正数（磅值）")
    if args.skip_first < 0:
        raise ToolError(f"--skip-first 不能为负数，收到：{args.skip_first}")
    if args.en_size <= 0:
        raise ToolError(f"--en-size 必须是正数（磅值），收到：{args.en_size}")
    en_size = Pt(args.en_size)

    en_rows = read_tsv(src)
    zh_rows: list[tuple[int, str]] = []
    if mode == "bilingual":
        if not args.src_zh:
            raise ToolError("bilingual 模式必须用 --src-zh 指定中文译文文件")
        zh_path = Path(args.src_zh).expanduser()
        zh_rows = read_tsv(zh_path)
        if len(zh_rows) != len(en_rows):
            raise ToolError(
                f"中英段落数不一致：英文 {len(en_rows)} 段，中文 {len(zh_rows)} 段。"
                "请先对齐段落数（翻译应逐段一一对应）后再导出"
            )

    # --skip-first：源文件前 N 段（含中英文）视为已由 --title 承担，不再渲染
    skipped = 0
    if args.skip_first:
        skipped = min(args.skip_first, len(en_rows))
        en_rows = en_rows[skipped:]
        if mode == "bilingual":
            zh_rows = zh_rows[skipped:]

    page_breaks = set()
    if args.page_break_after:
        page_breaks = parse_int_list(args.page_break_after, "--page-break-after")

    total = len(en_rows)
    if args.stamp_right:
        body_count = total - 1  # 最后一段作落款
        if body_count < 0:
            raise ToolError("源文件为空，无法把最后一段作为落款")
    else:
        body_count = total

    doc = Document()
    setup_normal_style(doc)

    title_text = args.title if args.title else src.stem
    add_title(doc, title_text, args.title_level, args.title_font)
    if not args.skip_first:
        doc.add_paragraph()  # 标题下空一行（--skip-first 时基准成品无此空行，故省略）

    zh_map = {n: t for n, t in zh_rows}
    blank_added = 0
    last_par = None

    for idx in range(body_count):
        num, en_text = en_rows[idx]
        zh_text = zh_map.get(zh_rows[idx][0], "") if mode == "bilingual" else en_text
        if is_blank(en_text) and (mode == "zh" or is_blank(zh_text)):
            # 空段落照原样保留为空行，不套正文格式
            last_par = doc.add_paragraph()
        else:
            if mode == "bilingual":
                if en_text.strip():
                    add_en(doc, en_text, en_size)
                if zh_text.strip():
                    last_par = add_zh(doc, zh_text)
                else:
                    last_par = doc.add_paragraph()
            else:
                last_par = add_body(doc, en_text)

        if idx + 1 in page_breaks and last_par is not None:
            last_par.add_run().add_break(WD_BREAK.PAGE)

        if mode == "bilingual" and args.blank_between:
            doc.add_paragraph()
            blank_added += 1

    if args.stamp_right:
        num, stamp_en = en_rows[-1]
        if mode == "bilingual":
            add_stamp(doc, stamp_en, is_en=True, en_size=en_size)
            add_stamp(doc, zh_map.get(num, stamp_en), is_en=False)
        else:
            add_stamp(doc, stamp_en, is_en=False)

    target = unique_path(out)
    target.parent.mkdir(parents=True, exist_ok=True)
    doc.save(str(target))

    if mode == "zh":
        zh_chars = count_chars(en_rows)
    else:
        zh_chars = count_chars(zh_rows)
    emit_ok(
        "export",
        mode=mode,
        out=str(target),
        paras=len(doc.paragraphs),
        src_paras=total,
        skipped=skipped,
        zh_chars=zh_chars,
        blanks=blank_added,
        bytes=target.stat().st_size,
    )


# ================================================================ 入口
def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(
        prog=PROG,
        formatter_class=argparse.RawDescriptionHelpFormatter,
        description="tlbook：把 docx 导出段落、合并硬折行、渲染成 Word（纯中文 / 中英对照）。",
        epilog=(
            "典型工作流：\n"
            "  python tlbook.py extract --src 原文.docx --out parts.txt\n"
            "  python tlbook.py merge --src parts.txt --out merged.txt --log merge.log\n"
            "  python tlbook.py export --src merged.txt --out 成品.docx --mode zh --title 书名\n"
            "\n每个子命令结束时输出 OK/FAIL 协议行，供自动化判断成败。"
        ),
    )
    sub = ap.add_subparsers(dest="cmd", metavar="<子命令>")

    p1 = sub.add_parser(
        "extract",
        help="把 docx 按文档顺序导出为「序号<TAB>文本」（含空段落）",
        description="用 python-docx 按文档顺序导出全部段落（含空段落），每行「序号<TAB>文本」。",
    )
    p1.add_argument("--src", required=True, help="输入 docx 路径")
    p1.add_argument("--out", required=True, help="输出文本路径（同名会自动加 _1/_2）")
    p1.set_defaults(func=cmd_extract)

    p2 = sub.add_parser(
        "merge",
        help="合并被硬折行拆断的段落（R0/R1/R2/R3 + 标签行护栏）",
        description=(
            "按规则合并硬折行：R2 断词去连字符、R1 小写续行补空格、"
            "R3 短行大写续行（图注/日期/短标签行受保护）。默认对全文所有段落尝试合并。"
        ),
    )
    p2.add_argument("--src", required=True, help="输入文本（序号<TAB>文本）")
    p2.add_argument("--out", required=True, help="输出文本路径")
    p2.add_argument("--log", default=None, help="合并明细日志路径（可选）")
    p2.add_argument("--merge-start", type=int, default=None, help="合并区间起始段号（含），默认不限")
    p2.add_argument("--merge-end", type=int, default=None, help="合并区间结束段号（含），默认不限")
    p2.add_argument(
        "--anchors",
        default=None,
        help="结构锚点段号，逗号分隔如 78,149,315（锚点段不吞并也不被并入），默认不加锚点",
    )
    p2.set_defaults(func=cmd_merge)

    p3 = sub.add_parser(
        "export",
        help="把「序号<TAB>文本」渲染成 Word 文档（纯中文 / 中英对照）",
        description=(
            "生成 docx：宋体三号主标题居中加粗，正文宋体小四、两端对齐、1.5 倍行距、首行缩进 2 字符；"
            "对照版英文用 Times New Roman 五号深灰、中文用宋体黑色。"
        ),
    )
    p3.add_argument("--src", required=True, help="英文原文 / 中文文本（序号<TAB>文本）")
    p3.add_argument("--src-zh", default=None, help="中文译文文件（bilingual 模式必需，须与 --src 段数一致）")
    p3.add_argument("--out", required=True, help="输出 docx 路径")
    p3.add_argument("--mode", choices=["zh", "bilingual"], default="zh", help="zh 纯中文 / bilingual 中英对照")
    p3.add_argument("--title", default=None, help="主标题（书名/章名），默认取源文件名")
    p3.add_argument("--title-level", type=float, default=16, help="主标题字号磅值，默认 16（三号）")
    p3.add_argument("--title-font", default=TITLE_FONT, help=f"主标题字体，默认 {TITLE_FONT}，可传 黑体")
    p3.add_argument(
        "--skip-first",
        type=int,
        default=0,
        metavar="N",
        help="跳过源文件前 N 段不渲染（中英两个源都跳过同样段数），默认 0；"
        "用于源文件首段即标题、已由 --title 承担时避免标题重复",
    )
    p3.add_argument(
        "--en-size",
        type=float,
        default=10.5,
        metavar="PT",
        help="对照版英文字号磅值，默认 10.5（五号）",
    )
    p3.add_argument("--blank-between", type=int, default=1, help="对照版每组后是否插空行，0/1，默认 1")
    p3.add_argument(
        "--page-break-after",
        default=None,
        help="在指定段号后插入分页符，逗号分隔，如 17,40（可多次用逗号累积）",
    )
    p3.add_argument("--stamp-right", action="store_true", help="把最后一段作为落款，右对齐且不缩进")
    p3.set_defaults(func=cmd_export)

    return ap


def main(argv: list[str] | None = None) -> int:
    ap = build_parser()
    args = ap.parse_args(argv)
    if not getattr(args, "cmd", None):
        ap.print_help()
        return 0
    try:
        args.func(args)
    except ToolError as e:
        emit_fail(args.cmd, str(e), 1)
    except FileNotFoundError as e:
        emit_fail(args.cmd, f"文件不存在：{e.filename}", 1)
    except PermissionError as e:
        emit_fail(args.cmd, f"没有权限读写文件（可能被 Word 占用）：{e.filename}", 1)
    except SystemExit:
        raise
    except Exception as e:  # 兜底：仍输出协议行，便于技能判断
        emit_fail(args.cmd, f"未知错误 {type(e).__name__}: {e}", 3)
    return 0


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.exit(main())
