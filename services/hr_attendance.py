"""HR enters attendance for people who do not punch (CEO, GM, AGM, Director, DGM ...): a whole month at once.

Every working day gets an in and an out punch at the employee's shift times (source MANUAL, note "HR month entry").
Weekly off days, holidays, approved leave, days before joining / after leaving and days still to come are skipped
automatically; days that already have a punch are left as they are.
"""
from __future__ import annotations

from datetime import date, datetime, time, timedelta

from sqlalchemy import select

from models import AttendanceLog, Employee, Holiday, Leave, Shift, SpecialHoliday
from services.policy import weekend_set
from services.processing import holiday_applies, month_bounds, weekly_off_for
from timeutil import now_local

NOTE = "HR month entry"


def shift_times(e: Employee, shifts: dict[int, Shift], default: Shift | None) -> tuple[time, time]:
    s = shifts.get(e.shift_id) if e.shift_id else None
    s = s or default
    return (s.start, s.end) if s else (time(9, 0), time(18, 0))


def month_grid(db, emps: list[Employee], y: int, m: int) -> dict:
    """{'days': [date...], 'rows': [{'e': emp, 'cells': [(kind, label, day)], 'start', 'end', 'work'}]}.
    kind: WORK (tick by default) / DONE (already punched) / OFF / HOLIDAY / LEAVE / OUT (not employed) / FUTURE."""
    first, last = month_bounds(y, m)
    today = now_local().date()
    days = [first + timedelta(days=i) for i in range((last - first).days + 1)]
    all_shifts = list(db.scalars(select(Shift)))
    shifts = {s.id: s for s in all_shifts}
    default = next((s for s in all_shifts if s.code == "GENERAL"), None)
    weekend = weekend_set(db)
    holidays = {h.day: h.name for h in db.scalars(select(Holiday).where(Holiday.day >= first, Holiday.day <= last))}
    specials = list(db.scalars(select(SpecialHoliday).where(SpecialHoliday.day >= first, SpecialHoliday.day <= last)))
    ids = [e.id for e in emps]
    leave: dict[int, dict[date, str]] = {}
    for lv in db.scalars(select(Leave).where(Leave.employee_id.in_(ids or [0]), Leave.status == "APPROVED",
                                             Leave.start_date <= last, Leave.end_date >= first)):
        d = max(lv.start_date, first)
        while d <= min(lv.end_date, last):
            leave.setdefault(lv.employee_id, {})[d] = lv.leave_type
            d += timedelta(days=1)
    cards = [e.card_no for e in emps if e.card_no]
    punched: dict[str, set[date]] = {}
    lo = datetime.combine(first, time.min)
    hi = datetime.combine(last + timedelta(days=1), time.min)
    for card, t in db.execute(select(AttendanceLog.card_no, AttendanceLog.punch_time).where(
            AttendanceLog.card_no.in_(cards or ["-"]), AttendanceLog.punch_time >= lo, AttendanceLog.punch_time < hi)):
        punched.setdefault(card, set()).add(t.date())
    rows = []
    for e in emps:
        off = weekly_off_for(e, shifts[e.shift_id].weekly_off if e.shift_id in shifts else None, weekend)
        own_hol = {h.day: h.name for h in specials if holiday_applies(h, e)}
        start, end = shift_times(e, shifts, default)
        cells = []
        for d in days:
            if d > today:
                kind, label = "FUTURE", ""
            elif (e.joined_on and d < e.joined_on) or (e.left_on and d > e.left_on):
                kind, label = "OUT", "-"
            elif d in punched.get(e.card_no, set()):
                kind, label = "DONE", "✓"
            elif d in leave.get(e.id, {}):
                kind, label = "LEAVE", "LV"
            elif d in holidays or d in own_hol:
                kind, label = "HOLIDAY", "H"
            elif d.weekday() in off:
                kind, label = "OFF", "W"
            else:
                kind, label = "WORK", ""
            cells.append((kind, label, d))
        rows.append({"e": e, "cells": cells, "start": start, "end": end,
                     "work": sum(1 for c in cells if c[0] == "WORK")})
    return {"days": days, "rows": rows}


def punch_pair(d: date, start: time, end: time) -> tuple[datetime, datetime]:
    t_in = datetime.combine(d, start)
    t_out = datetime.combine(d + timedelta(days=1) if end <= start else d, end)     # night shift ends next day
    return t_in, t_out
