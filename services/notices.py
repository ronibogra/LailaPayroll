"""Digital notice board: management notices shown on the employees' phone home screen, with a phone notification.

A notice goes to everyone, one company, or one department of a company. It shows from its publish time until the
expiry date (or until it is switched off). Reads are recorded so HR can see who has not opened it yet."""
from __future__ import annotations

import re
from datetime import datetime
from pathlib import Path

from sqlalchemy import select, func, or_
from sqlalchemy.orm import Session

from config import DATA_DIR
from models import Notice, NoticeRead, Employee
from timeutil import now_local

PRIORITIES = {"NORMAL": "Notice", "IMPORTANT": "Important", "URGENT": "Urgent"}
FILE_TYPES = {".pdf": "application/pdf", ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png"}
MAX_FILE = 5 * 1024 * 1024
FILE_DIR = DATA_DIR / "notices"


def _visible(now: datetime):
    return (Notice.active == True, Notice.publish_at <= now,  # noqa: E712
            or_(Notice.expires_on.is_(None), Notice.expires_on >= now.date()))


def _for(emp: Employee):
    return (or_(Notice.company_id.is_(None), Notice.company_id == emp.company_id),
            or_(Notice.department_id.is_(None), Notice.department_id == emp.department_id))


def for_employee(db: Session, emp: Employee, limit: int = 40) -> list[tuple[Notice, bool]]:
    """Notices this employee sees now, pinned first then newest; with 'already read'."""
    now = now_local()
    rows = list(db.scalars(select(Notice).where(*_visible(now), *_for(emp))
                           .order_by(Notice.pinned.desc(), Notice.publish_at.desc()).limit(limit)))
    read = set(db.scalars(select(NoticeRead.notice_id).where(NoticeRead.employee_id == emp.id,
                                                             NoticeRead.notice_id.in_([n.id for n in rows] or [0]))))
    return [(n, n.id in read) for n in rows]


def unread_count(db: Session, emp: Employee) -> int:
    return sum(1 for _, r in for_employee(db, emp) if not r)


def get_for(db: Session, emp: Employee, notice_id: int) -> Notice | None:
    return db.scalar(select(Notice).where(Notice.id == notice_id, *_visible(now_local()), *_for(emp)))


def mark_read(db: Session, n: Notice, emp: Employee) -> None:
    if not db.scalar(select(NoticeRead.id).where(NoticeRead.notice_id == n.id, NoticeRead.employee_id == emp.id)):
        db.add(NoticeRead(notice_id=n.id, employee_id=emp.id))
        db.commit()


def audience(db: Session, n: Notice):
    """Active employees the notice is for (query)."""
    q = select(Employee).where(Employee.employment_status == "ACTIVE")
    if n.company_id:
        q = q.where(Employee.company_id == n.company_id)
    if n.department_id:
        q = q.where(Employee.department_id == n.department_id)
    return q


def stats(db: Session, notices: list[Notice]) -> dict[int, tuple[int, int]]:
    """notice id -> (read, audience)."""
    out = {}
    for n in notices:
        total = db.scalar(select(func.count()).select_from(audience(db, n).subquery())) or 0
        read = db.scalar(select(func.count(NoticeRead.id)).join(Employee, Employee.id == NoticeRead.employee_id)
                         .where(NoticeRead.notice_id == n.id, Employee.employment_status == "ACTIVE")) or 0
        out[n.id] = (min(read, total), total)
    return out


def readers(db: Session, n: Notice) -> tuple[list[tuple[Employee, datetime]], list[Employee]]:
    """(who read it with when, who has not read it yet)."""
    when = dict(db.execute(select(NoticeRead.employee_id, NoticeRead.read_at).where(NoticeRead.notice_id == n.id)).all())
    emps = list(db.scalars(audience(db, n).order_by(Employee.employee_code)))
    read = sorted([(e, when[e.id]) for e in emps if e.id in when], key=lambda x: x[1], reverse=True)
    return read, [e for e in emps if e.id not in when]


def save_file(n: Notice, filename: str, content: bytes) -> None:
    ext = Path(filename or "").suffix.lower()
    if ext not in FILE_TYPES:
        raise ValueError("attachment must be a PDF, JPG or PNG file")
    if len(content) > MAX_FILE:
        raise ValueError("attachment is larger than 5 MB")
    FILE_DIR.mkdir(parents=True, exist_ok=True)
    remove_file(n)
    name = f"notice_{n.id}{ext}"
    (FILE_DIR / name).write_bytes(content)
    n.attachment = name
    n.attachment_name = re.sub(r"[^\w .()-]", "_", Path(filename).name)[:200]


def remove_file(n: Notice) -> None:
    if n.attachment:
        (FILE_DIR / n.attachment).unlink(missing_ok=True)
    n.attachment = n.attachment_name = None


def file_path(n: Notice) -> Path | None:
    p = FILE_DIR / n.attachment if n.attachment else None
    return p if p and p.is_file() else None


def snippet(text: str, n: int = 140) -> str:
    t = " ".join((text or "").split())
    return t if len(t) <= n else t[: n - 1].rstrip() + "…"
