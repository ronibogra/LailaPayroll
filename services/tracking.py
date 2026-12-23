"""Employee location tracking - only for employees an Admin switched it on for, only on work days and in work hours.

The LAILA Punch app sends the phone's location about every N minutes (the phone decides the exact moment; power
saving can delay it). The server refuses and does not store anything outside the window or for anyone not switched
on, so the rule is kept even if a phone sends more. The employee sees on the phone that sharing is on."""
from __future__ import annotations

from datetime import date, datetime, time, timedelta

from sqlalchemy import select, func, delete
from sqlalchemy.orm import Session

from models import Employee, LocationPing
from services.policy import get_setting, set_setting
from timeutil import now_local

DAY_NAMES = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"]
DEFAULTS = {"track_interval": "15", "track_start": "08:00", "track_end": "20:00", "track_days": "012356",
            "track_keep_days": "90"}
_last_purge = [date.min]


def conf(db: Session) -> dict:
    c = {k: get_setting(db, k, default=v) or v for k, v in DEFAULTS.items()}
    c["interval"] = max(15, int(c["track_interval"] or 15))     # Android cannot wake an app more often than 15 min
    c["start"] = time.fromisoformat(c["track_start"])
    c["end"] = time.fromisoformat(c["track_end"])
    c["days"] = {int(d) for d in c["track_days"] if d.isdigit()}
    c["keep"] = max(7, int(c["track_keep_days"] or 90))
    c["days_text"] = ", ".join(DAY_NAMES[d] for d in sorted(c["days"])) or "no day"
    return c


def save_conf(db: Session, interval: int, start: str, end: str, days: list[str], keep: int) -> None:
    s, e = time.fromisoformat(start), time.fromisoformat(end)
    if e <= s:
        raise ValueError("the end time must be after the start time")
    set_setting(db, "track_interval", str(max(15, min(int(interval), 240))), commit=False)
    set_setting(db, "track_start", s.strftime("%H:%M"), commit=False)
    set_setting(db, "track_end", e.strftime("%H:%M"), commit=False)
    set_setting(db, "track_days", "".join(sorted(d for d in days if d in "0123456")), commit=False)
    set_setting(db, "track_keep_days", str(max(7, min(int(keep), 730))), commit=False)
    db.commit()


def in_window(c: dict, t: datetime) -> bool:
    return t.weekday() in c["days"] and c["start"] <= t.time() <= c["end"]


def for_phone(db: Session, emp: Employee) -> dict:
    """What the phone needs to know (sent with every sync)."""
    c = conf(db)
    on = bool(emp.track_location) and emp.employment_status == "ACTIVE"
    return {"enabled": on, "interval": c["interval"], "start": c["track_start"], "end": c["track_end"],
            "days": sorted(c["days"]), "active_now": on and in_window(c, now_local())}


def record(db: Session, emp: Employee, lat: float, lon: float, accuracy: float = 0, battery: int | None = None,
           source: str = "APP", at: datetime | None = None) -> tuple[bool, str]:
    if not (emp.track_location and emp.employment_status == "ACTIVE"):
        return False, "tracking is off for you"
    if not (-90 <= lat <= 90 and -180 <= lon <= 180) or (lat == 0 and lon == 0):
        return False, "invalid location"
    now = now_local()
    t = at if at and now - timedelta(hours=6) <= at <= now + timedelta(minutes=5) else now
    c = conf(db)
    if not in_window(c, t):
        return False, "outside work hours - not stored"
    last = db.scalar(select(LocationPing.at).where(LocationPing.employee_id == emp.id)
                     .order_by(LocationPing.at.desc()).limit(1))
    if last and abs((t - last).total_seconds()) < 120:       # a burst (app open + background job) -> keep one
        return True, "already have a location for this moment"
    db.add(LocationPing(employee_id=emp.id, at=t, latitude=round(lat, 6), longitude=round(lon, 6),
                        accuracy=round(min(max(accuracy or 0, 0), 99999), 1),
                        battery=battery if battery is not None and 0 <= battery <= 100 else None,
                        source=source if source in ("APP", "PAGE") else "APP"))
    db.commit()
    purge(db, c)
    return True, "stored"


def purge(db: Session, c: dict | None = None, force: bool = False) -> int:
    """Delete locations older than the keep period (once a day)."""
    today = now_local().date()
    if not force and _last_purge[0] == today:
        return 0
    _last_purge[0] = today
    c = c or conf(db)
    n = db.execute(delete(LocationPing).where(LocationPing.at < datetime.combine(today - timedelta(days=c["keep"]),
                                                                                  time.min))).rowcount or 0
    db.commit()
    return n


def last_seen(db: Session, ids: list[int]) -> dict[int, LocationPing]:
    if not ids:
        return {}
    sub = (select(LocationPing.employee_id, func.max(LocationPing.at).label("m"))
           .where(LocationPing.employee_id.in_(ids)).group_by(LocationPing.employee_id).subquery())
    rows = db.scalars(select(LocationPing).join(sub, (LocationPing.employee_id == sub.c.employee_id)
                                                 & (LocationPing.at == sub.c.m)))
    return {p.employee_id: p for p in rows}


def day_route(db: Session, emp_id: int, day: date) -> list[LocationPing]:
    return list(db.scalars(select(LocationPing).where(
        LocationPing.employee_id == emp_id, LocationPing.at >= datetime.combine(day, time.min),
        LocationPing.at < datetime.combine(day + timedelta(days=1), time.min)).order_by(LocationPing.at)))


def route_km(points: list[LocationPing]) -> float:
    from services.mobile import distance_m
    good = [p for p in points if (p.accuracy or 0) <= 200]
    return round(sum(distance_m(a.latitude, a.longitude, b.latitude, b.longitude)
                     for a, b in zip(good, good[1:])) / 1000, 1)
