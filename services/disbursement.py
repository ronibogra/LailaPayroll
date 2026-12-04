"""Salary disbursement: bank advice letters, bank / mobile-banking upload files and the cash payment sheet.

Each employee has a pay mode (BANK, MOBILE, CASH) and bank / wallet + account no. in the profile.
The company's own salary account (debited by the bank) is set on the Payroll page."""
from __future__ import annotations

import io
from calendar import month_name
from collections import OrderedDict
from datetime import date
from decimal import Decimal

from services.appointment import taka_words

MODES = {"BANK": "Bank transfer", "MOBILE": "Mobile banking (bKash / Nagad / Rocket)", "CASH": "Cash"}
BANK_KEYS = ("bank_name", "branch", "branch_address", "routing_no", "account_name", "account_no", "addressed_to",
             "signatory1", "signatory2")
BANK_LABELS = {"bank_name": "Bank", "branch": "Branch", "branch_address": "Branch address", "routing_no": "Routing no.",
               "account_name": "Account name", "account_no": "Account no.", "addressed_to": "Letter to (default: The Manager)",
               "signatory1": "Signatory 1 (name, title)", "signatory2": "Signatory 2 (name, title)"}


def split(net, mode: str, split_mode: str, split_value) -> tuple[Decimal, Decimal]:
    """(to bank / wallet, in cash) for one net pay."""
    net = Decimal(str(net or 0))
    if net <= 0:
        return Decimal(0), Decimal(0)
    if mode not in ("BANK", "MOBILE"):
        return Decimal(0), net
    v = Decimal(str(split_value or 0))
    if split_mode == "FIXED" and v > 0:
        bank = min(v, net)
    elif split_mode == "PERCENT" and 0 < v < 100:
        bank = (net * v / 100).quantize(Decimal(1))
    else:
        bank = net
    return bank, net - bank


def bank_part(l) -> Decimal:
    if l.bank_amount is not None:
        return Decimal(l.bank_amount)
    return Decimal(l.net_pay) if l.payment_mode in ("BANK", "MOBILE") and l.net_pay > 0 else Decimal(0)


def cash_part(l) -> Decimal:
    if l.cash_amount is not None:
        return Decimal(l.cash_amount)
    return Decimal(l.net_pay) if l.payment_mode not in ("BANK", "MOBILE") and l.net_pay > 0 else Decimal(0)


def totals(lines) -> dict:
    """Amounts per channel (a split employee counts in both)."""
    out = {"BANK": Decimal(0), "MOBILE": Decimal(0), "CASH": Decimal(0)}
    people = {"BANK": 0, "MOBILE": 0, "CASH": 0}
    for l in lines:
        b, c = bank_part(l), cash_part(l)
        if b > 0 and l.payment_mode in ("BANK", "MOBILE"):
            out[l.payment_mode] += b
            people[l.payment_mode] += 1
        if c > 0:
            out["CASH"] += c
            people["CASH"] += 1
    return {"amount": out, "people": people}


def company_bank(db, company_id: int) -> dict:
    from services.policy import get_setting
    return {k: get_setting(db, f"salary_bank.{k}", company_id, default="") or "" for k in BANK_KEYS}


def group_by(lines, mode: str) -> "OrderedDict[str, list]":
    out: OrderedDict[str, list] = OrderedDict()
    for l in sorted((l for l in lines if l.payment_mode == mode and bank_part(l) > 0),
                    key=lambda l: ((l.bank_name or "").strip().lower(), l.employee_code)):
        out.setdefault((l.bank_name or "(bank not set)").strip() or "(bank not set)", []).append(l)
    return out


def problems(lines) -> list[str]:
    """Things to fix before paying: missing account numbers, duplicates."""
    out, seen = [], {}
    for l in lines:
        if l.payment_mode in ("BANK", "MOBILE") and bank_part(l) > 0:
            if not (l.account_no or "").strip():
                out.append(f"{l.employee_code} {l.full_name}: {l.payment_mode.lower()} pay but no account / wallet no.")
            elif l.payment_mode == "MOBILE" and not (l.account_no.strip().isdigit() and len(l.account_no.strip()) == 11):
                out.append(f"{l.employee_code} {l.full_name}: wallet number {l.account_no} is not 11 digits")
            if l.payment_mode == "BANK" and not (l.bank_name or "").strip():
                out.append(f"{l.employee_code} {l.full_name}: bank name missing")
            acc = (l.account_no or "").strip()
            if acc and acc in seen:
                out.append(f"{l.employee_code} and {seen[acc]} have the same account no. {acc}")
            seen.setdefault(acc, l.employee_code)
    return out


# ------------------------------------------------------------------ documents, organised by company
def company_sections(db, runs) -> list[dict]:
    """One section per company payroll: its own heading, address and salary bank account. A company without its
    own account uses the Head Office account (Payroll page, all companies)."""
    head = company_bank(db, 0)
    out = []
    for r in sorted(runs, key=lambda r: r.company.code):
        bank = company_bank(db, r.company_id)
        if not (bank.get("bank_name") or bank.get("account_no")):
            bank = head
        out.append({"company": r.company, "lines": list(r.lines), "bank": bank, "status": r.status})
    return out


def _docs(sections, y: int, m: int, letter_date: date) -> list[dict]:
    """Every page to print, as plain data (the PDF, Word and Excel builders all use it)."""
    period = f"{month_name[m]} {y}"
    docs = []
    for sec in sections:
        comp, lines, bank = sec["company"], sec["lines"], sec["bank"]
        banks = group_by(lines, "BANK")
        own = (bank.get("bank_name") or "").strip()
        if own and banks:      # one letter to the company's bank; other banks are paid by BEFTN through it
            letters = [(own, [l for ls in banks.values() for l in ls], True)]
        else:
            letters = [(name, ls, False) for name, ls in banks.items()]
        for n, (name, ls, multi) in enumerate(letters, 1):
            total = sum((bank_part(l) for l in ls), Decimal(0))
            others = sorted({(l.bank_name or "").strip() for l in ls} - {own}) if multi else []
            acct = bank.get("account_no") or "____________________"
            acct_name = bank.get("account_name") or comp.name
            to = [bank.get("addressed_to") or "The Manager", name if not own or multi else name,
                  bank.get("branch") or "", bank.get("branch_address") or ""]
            text = (f"Please debit our account {acct_name}, A/C no. {acct}"
                    + (f" (routing no. {bank['routing_no']})" if bank.get("routing_no") else "")
                    + f", by Tk {total:,.2f} ({taka_words(total)}) and credit the salary for {period} to the "
                      f"accounts of our {len(ls)} employee(s) listed below."
                    + (" Accounts with other banks (" + ", ".join(o or "bank not set" for o in others)
                       + ") may please be credited through BEFTN." if others else ""))
            if multi:
                head_ = ["SL", "Emp ID", "Account name", "Bank", "Account no.", "Amount (Tk)"]
                rows = [[i, l.employee_code, l.full_name, l.bank_name or "", l.account_no or "", bank_part(l)]
                        for i, l in enumerate(ls, 1)]
            else:
                head_ = ["SL", "Emp ID", "Account name", "Account no.", "Amount (Tk)"]
                rows = [[i, l.employee_code, l.full_name, l.account_no or "", bank_part(l)] for i, l in enumerate(ls, 1)]
            docs.append({"kind": "letter", "company": comp, "status": sec["status"], "bank": name,
                         "ref": f"{comp.code}/ACC/SAL/{y}{m:02d}/{n:02d}", "date": letter_date, "to": [t for t in to if t],
                         "subject": f"Request to transfer salary of {period} - Tk {total:,.2f}", "text": text,
                         "head": head_, "rows": rows, "total": total,
                         "signs": [bank.get("signatory1") or "Authorised signatory",
                                   bank.get("signatory2") or "Authorised signatory"]})
        mob = [l for g in group_by(lines, "MOBILE").values() for l in g]
        if mob:
            total = sum((bank_part(l) for l in mob), Decimal(0))
            docs.append({"kind": "mobile", "company": comp, "status": sec["status"],
                         "title": f"Mobile banking payment list - {period}",
                         "text": f"{len(mob)} employee(s), total Tk {total:,.2f} ({taka_words(total)})",
                         "head": ["SL", "Emp ID", "Name", "Wallet", "Number", "Amount (Tk)"],
                         "rows": [[i, l.employee_code, l.full_name, l.bank_name or "", l.account_no or "", bank_part(l)]
                                  for i, l in enumerate(mob, 1)], "total": total,
                         "signs": ["Prepared by", "Checked by", "Approved by"]})
        cash = sorted((l for l in lines if cash_part(l) > 0), key=lambda l: (l.department, l.employee_code))
        if cash:
            total = sum((cash_part(l) for l in cash), Decimal(0))
            docs.append({"kind": "cash", "company": comp, "status": sec["status"],
                         "title": f"Cash salary payment sheet - {period}",
                         "text": f"{len(cash)} employee(s), total Tk {total:,.2f} ({taka_words(total)})",
                         "head": ["SL", "Emp ID", "Name", "Department", "Amount (Tk)", "Signature"],
                         "rows": [[i, l.employee_code, l.full_name + (" (part)" if bank_part(l) > 0 else ""),
                                   l.department or "", cash_part(l), ""] for i, l in enumerate(cash, 1)],
                         "total": total, "signs": ["Prepared by", "Checked by", "Approved by"]})
    return docs


def _money_col(doc) -> int:
    return doc["head"].index("Amount (Tk)")


def summary_rows(sections) -> list[list]:
    out = []
    for sec in sections:
        t = totals(sec["lines"])
        out.append([sec["company"].code, sec["company"].name, len(sec["lines"]), t["amount"]["BANK"],
                    t["amount"]["MOBILE"], t["amount"]["CASH"],
                    t["amount"]["BANK"] + t["amount"]["MOBILE"] + t["amount"]["CASH"], sec["bank"].get("bank_name") or "",
                    sec["bank"].get("account_no") or ""])
    return out


def transfer_xlsx(sections, y: int, m: int) -> bytes:
    """Summary by company, then for every company: one sheet per bank, mobile wallets and the cash sheet."""
    from openpyxl import Workbook
    from openpyxl.styles import Alignment, Font, PatternFill
    period = f"{month_name[m]} {y}"
    wb = Workbook()
    ws = wb.active
    ws.title = "Summary"
    ws.append([f"Salary payment summary - {period}"])
    ws["A1"].font = Font(bold=True, size=13)
    ws.append(["Code", "Company", "Employees", "Bank (Tk)", "Mobile (Tk)", "Cash (Tk)", "Total (Tk)", "Salary bank",
               "Account no."])
    for c in ws[2]:
        c.font, c.fill = Font(bold=True, color="FFFFFF"), PatternFill("solid", fgColor="E8332F")
    rows = summary_rows(sections)
    for r in rows:
        ws.append([r[0], r[1], r[2], float(r[3]), float(r[4]), float(r[5]), float(r[6]), r[7], r[8]])
    ws.append(["", "Total", sum(r[2] for r in rows)] + [float(sum(r[i] for r in rows)) for i in (3, 4, 5, 6)])
    for c in ws[ws.max_row]:
        c.font = Font(bold=True)
    for r in range(3, ws.max_row + 1):
        for col in (4, 5, 6, 7):
            ws.cell(r, col).number_format = "#,##0.00"
    for col, w in zip("ABCDEFGHI", (9, 34, 11, 15, 15, 15, 16, 26, 22)):
        ws.column_dimensions[col].width = w
    for d in _docs(sections, y, m, date.today()):
        comp = d["company"]
        name = {"letter": d.get("bank", "Bank"), "mobile": "Mobile", "cash": "Cash"}[d["kind"]]
        title = f"{comp.code} {name}"[:31].replace("/", "-").replace("\\", "-").replace(":", "")
        while title in wb.sheetnames:
            title = title[:28] + str(len(wb.sheetnames))
        sh = wb.create_sheet(title)
        sh.append([comp.name])
        sh["A1"].font = Font(bold=True, size=13, color="E8332F")
        sh.append([comp.address or ""])
        sh.append([d.get("subject") or d.get("title")])
        sh["A3"].font = Font(bold=True)
        if d["kind"] == "letter":
            sh.append(["To: " + ", ".join(d["to"])])
        sh.append([])
        sh.append(d["head"])
        hr = sh.max_row
        for c in sh[hr]:
            c.font, c.fill = Font(bold=True, color="FFFFFF"), PatternFill("solid", fgColor="E8332F")
        mc = _money_col(d) + 1
        for r in d["rows"]:
            sh.append([float(v) if isinstance(v, Decimal) else v for v in r])
        tot = [""] * len(d["head"])
        tot[mc - 2], tot[mc - 1] = "Total", float(d["total"])
        sh.append(tot)
        for c in sh[sh.max_row]:
            c.font = Font(bold=True)
        for r in range(hr + 1, sh.max_row + 1):
            sh.cell(r, mc).number_format = "#,##0.00"
            for col, h in enumerate(d["head"], 1):
                if h in ("Account no.", "Number"):
                    sh.cell(r, col).number_format = "@"          # keep leading zeros
            if d["kind"] == "cash":
                sh.row_dimensions[r].height = 24
                sh.cell(r, len(d["head"])).alignment = Alignment(vertical="center")
        for col, w in zip("ABCDEF", (6, 14, 32, 24, 22, 20)):
            sh.column_dimensions[col].width = w
    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


def payment_pdf(sections, y: int, m: int, letter_date: date | None = None) -> bytes:
    """For every company: bank advice letter(s), mobile banking list, cash sheet - each page headed by that
    company's own name and address (no logo)."""
    from reportlab.lib import colors
    from reportlab.lib.pagesizes import A4
    from reportlab.lib.styles import ParagraphStyle
    from reportlab.lib.units import mm
    from reportlab.platypus import (BaseDocTemplate, Flowable, Frame, PageBreak, PageTemplate, Paragraph, Spacer,
                                    Table, TableStyle)
    from xml.sax.saxutils import escape

    from services.branding import BRAND

    letter_date = letter_date or date.today()
    period = f"{month_name[m]} {y}"
    W, H = A4
    body = ParagraphStyle("b", fontName="Helvetica", fontSize=10, leading=14)
    h = ParagraphStyle("h", fontName="Helvetica-Bold", fontSize=12, leading=16, spaceAfter=6)
    cell = ParagraphStyle("c", fontName="Helvetica", fontSize=8.6, leading=10)
    state = {"company": None, "status": "FINAL"}

    class Use(Flowable):          # marks which company the page belongs to (read when the page is finished)
        def __init__(self, comp, status):
            super().__init__()
            self.comp, self.status = comp, status

        def wrap(self, *a):
            return 0, 0

        def draw(self):
            state["company"], state["status"] = self.comp, self.status

    def table(d):
        mc = _money_col(d)
        rows = [[(Paragraph(escape(str(v)), cell) if isinstance(v, str) and len(v) > 22 else
                  (f"{v:,.2f}" if isinstance(v, Decimal) else v)) for v in r] for r in d["rows"]]
        tot = [""] * len(d["head"])
        tot[mc - 1], tot[mc] = "Total", f"{d['total']:,.2f}"
        widths = {5: [12, 24, 62, 45, 32], 6: [10, 21, 50, 37, 34, 28]}[len(d["head"])]
        if d["kind"] == "cash":
            widths = [11, 22, 55, 35, 27, 30]
        elif d["kind"] == "mobile":
            widths = [11, 22, 55, 25, 32, 30]
        t = Table([d["head"]] + rows + [tot], colWidths=[w * mm for w in widths], repeatRows=1)
        st = [("FONT", (0, 0), (-1, -1), "Helvetica", 8.8), ("FONT", (0, 0), (-1, 0), "Helvetica-Bold", 8.8),
              ("FONT", (0, -1), (-1, -1), "Helvetica-Bold", 9), ("BACKGROUND", (0, 0), (-1, 0), colors.HexColor("#E8332F")),
              ("TEXTCOLOR", (0, 0), (-1, 0), colors.white), ("GRID", (0, 0), (-1, -1), 0.3, colors.HexColor("#b8bec8")),
              ("ALIGN", (mc, 0), (mc, -1), "RIGHT"), ("VALIGN", (0, 0), (-1, -1), "MIDDLE"),
              ("ROWBACKGROUNDS", (0, 1), (-1, -2), [colors.white, colors.HexColor("#f7f8fa")])]
        if d["kind"] == "cash":
            st += [("BOTTOMPADDING", (0, 1), (-1, -2), 9), ("TOPPADDING", (0, 1), (-1, -2), 9)]
        t.setStyle(TableStyle(st))
        return t

    story = []
    for d in _docs(sections, y, m, letter_date):
        story.append(Use(d["company"], d["status"]))
        if d["kind"] == "letter":
            story.append(Paragraph(f"Ref: {escape(d['ref'])} &nbsp;&nbsp;&nbsp; Date: {d['date']:%d %B %Y}", body))
            story.append(Spacer(1, 10))
            to = d["to"]
            story.append(Paragraph("To<br/>" + escape(to[0]) + "".join(
                f"<br/>{'<b>' if i == 1 else ''}{escape(t)}{'</b>' if i == 1 else ''}" for i, t in enumerate(to[1:], 1)),
                body))
            story.append(Spacer(1, 10))
            story.append(Paragraph(f"<u><b>Subject: {escape(d['subject'])}</b></u>", body))
            story.append(Spacer(1, 8))
            story.append(Paragraph("Dear Sir / Madam,<br/>" + escape(d["text"]), body))
        else:
            story.append(Paragraph(escape(d["title"]), h))
            story.append(Paragraph(escape(d["text"]), body))
        story.append(Spacer(1, 8))
        story.append(table(d))
        story.append(Spacer(1, 30 if d["kind"] == "letter" else 26))
        n = len(d["signs"])
        story.append(Table([[f"_____________________\n{s_}" for s_ in d["signs"]]], colWidths=[180 * mm / n] * n,
                           style=[("FONT", (0, 0), (-1, -1), "Helvetica", 9)]))
        story.append(PageBreak())
    if not story:
        story.append(Paragraph("Nobody in this payroll has a net pay to disburse.", body))
    else:
        story.pop()

    def decorate(canv, doc):
        from services.branding import company_logo
        comp = state["company"]
        canv.saveState()
        if comp is not None:
            tx = 15 * mm
            logo = company_logo(getattr(comp, "id", None))
            if logo:
                try:
                    canv.drawImage(str(logo), 15 * mm, H - 23 * mm, 13 * mm, 13 * mm, mask="auto",
                                   preserveAspectRatio=True)
                    tx = 31 * mm
                except Exception:  # noqa: BLE001
                    pass
            canv.setFillColor(colors.HexColor("#E8332F"))
            canv.setFont("Helvetica-Bold", 15)
            canv.drawString(tx, H - 16 * mm, comp.name[:60])
            canv.setFillColor(colors.HexColor("#555555"))
            canv.setFont("Helvetica", 8.5)
            canv.drawString(tx, H - 21 * mm, ((comp.address or BRAND.get("address") or "")[:105]))
            canv.setStrokeColor(colors.HexColor("#E8332F"))
            canv.line(15 * mm, H - 25 * mm, W - 15 * mm, H - 25 * mm)
            if state["status"] != "FINAL":
                canv.setFont("Helvetica-Bold", 9)
                canv.setFillColor(colors.HexColor("#b3261e"))
                canv.drawRightString(W - 15 * mm, H - 16 * mm, "DRAFT - payroll not final")
        canv.setFont("Helvetica", 7)
        canv.setFillColor(colors.HexColor("#888888"))
        canv.drawRightString(W - 15 * mm, 8.5 * mm, f"Salary {period} · page {doc.page}")
        canv.restoreState()

    buf = io.BytesIO()
    doc = BaseDocTemplate(buf, pagesize=A4, title=f"Salary payment {period}")
    frame = Frame(15 * mm, 17 * mm, W - 30 * mm, H - 17 * mm - 31 * mm, id="f", leftPadding=0, rightPadding=0)
    doc.addPageTemplates([PageTemplate(id="p", frames=[frame], onPageEnd=decorate)])
    doc.build(story)
    return buf.getvalue()


def payment_docx(sections, y: int, m: int, letter_date: date | None = None) -> bytes:
    """The same letters and sheets as a Word file (to edit before printing), one company after another."""
    from docx import Document
    from docx.enum.section import WD_SECTION
    from docx.enum.text import WD_ALIGN_PARAGRAPH
    from docx.oxml import OxmlElement
    from docx.oxml.ns import qn
    from docx.shared import Mm, Pt, RGBColor

    from services.branding import BRAND

    letter_date = letter_date or date.today()
    doc = Document()
    st = doc.styles["Normal"]
    st.font.name, st.font.size = "Arial", Pt(10)
    sec0 = doc.sections[0]
    sec0.page_height, sec0.page_width = Mm(297), Mm(210)
    sec0.left_margin = sec0.right_margin = Mm(15)
    sec0.top_margin, sec0.bottom_margin = Mm(14), Mm(14)

    def shade(c, hexcolor):
        tcpr = c._tc.get_or_add_tcPr()
        sh = OxmlElement("w:shd")
        sh.set(qn("w:val"), "clear")
        sh.set(qn("w:color"), "auto")
        sh.set(qn("w:fill"), hexcolor)
        tcpr.append(sh)

    current = None
    docs = _docs(sections, y, m, letter_date)
    for i, d in enumerate(docs):
        comp = d["company"]
        if i:
            section = doc.add_section(WD_SECTION.NEW_PAGE)
        else:
            section = doc.sections[0]
        if comp is not current:              # page header = this company's name and address
            section.header.is_linked_to_previous = False
            hp = section.header.paragraphs[0]
            hp.text = ""
            from services.branding import company_logo
            logo = company_logo(getattr(comp, "id", None))
            if logo:
                try:
                    hp.add_run().add_picture(str(logo), height=Mm(11))
                    hp.add_run("  ")
                except Exception:  # noqa: BLE001
                    pass
            r = hp.add_run(comp.name)
            r.bold, r.font.size, r.font.color.rgb = True, Pt(15), RGBColor(0xE8, 0x33, 0x2F)
            hp2 = section.header.add_paragraph(comp.address or BRAND.get("address") or "")
            hp2.runs[0].font.size, hp2.runs[0].font.color.rgb = Pt(8.5), RGBColor(0x55, 0x55, 0x55)
            if d["status"] != "FINAL":
                hp3 = section.header.add_paragraph("DRAFT - payroll not final")
                hp3.runs[0].font.size, hp3.runs[0].bold = Pt(9), True
                hp3.runs[0].font.color.rgb = RGBColor(0xB3, 0x26, 0x1E)
            current = comp
        if d["kind"] == "letter":
            doc.add_paragraph(f"Ref: {d['ref']}        Date: {d['date']:%d %B %Y}")
            p = doc.add_paragraph("To")
            for j, t in enumerate(d["to"]):
                run = p.add_run("\n" + t)
                run.bold = j == 1
            p = doc.add_paragraph()
            r = p.add_run("Subject: " + d["subject"])
            r.bold, r.underline = True, True
            doc.add_paragraph("Dear Sir / Madam,")
            doc.add_paragraph(d["text"])
        else:
            p = doc.add_paragraph()
            r = p.add_run(d["title"])
            r.bold, r.font.size = True, Pt(13)
            doc.add_paragraph(d["text"])
        mc = _money_col(d)
        t = doc.add_table(rows=1, cols=len(d["head"]))
        t.style = "Table Grid"
        for j, hd in enumerate(d["head"]):
            c = t.rows[0].cells[j]
            c.text = hd
            c.paragraphs[0].runs[0].bold = True
            c.paragraphs[0].runs[0].font.color.rgb = RGBColor(0xFF, 0xFF, 0xFF)
            shade(c, "E8332F")
        for row in d["rows"] + [[""] * (mc - 1) + ["Total", d["total"]] + [""] * (len(d["head"]) - mc - 1)]:
            cells = t.add_row().cells
            for j, v in enumerate(row):
                cells[j].text = f"{v:,.2f}" if isinstance(v, Decimal) else str(v)
                if j == mc:
                    cells[j].paragraphs[0].alignment = WD_ALIGN_PARAGRAPH.RIGHT
        for c in t.rows[-1].cells:
            for r in c.paragraphs[0].runs:
                r.bold = True
        for row in t.rows:
            for c in row.cells:
                for p in c.paragraphs:
                    for r in p.runs:
                        r.font.size = Pt(9)
        doc.add_paragraph("\n")
        sig = doc.add_table(rows=1, cols=len(d["signs"]))
        for j, s_ in enumerate(d["signs"]):
            sig.rows[0].cells[j].text = "_____________________\n" + s_
    if not docs:
        doc.add_paragraph("Nobody in this payroll has a net pay to disburse.")
    buf = io.BytesIO()
    doc.save(buf)
    return buf.getvalue()
