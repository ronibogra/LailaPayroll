"""Capacity check of an installed LailaPayroll (run by the Windows build pipeline after the end-to-end test).

Many phones and office users at the same time against the real installed server on the CI machine
(a small Windows VM: 4 vCPU, 16 GB). Prints requests per second and response times for each level.
Usage: python tests/load_test.py [http://127.0.0.1:8585]
"""
import statistics
import sys
import time
from concurrent.futures import ThreadPoolExecutor

import requests
import urllib3

urllib3.disable_warnings()
BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8585"
HTTPS = BASE.replace("http://", "https://").replace(":8585", ":8443")


def session(pool=400):
    s = requests.Session()
    a = requests.adapters.HTTPAdapter(pool_connections=4, pool_maxsize=pool)
    s.mount("http://", a)
    s.mount("https://", a)
    s.verify = False
    return s


def alive(tag):
    t = time.perf_counter()
    try:
        r = requests.get(BASE + "/health", timeout=30)
        print(f"   health after {tag}: {r.status_code} in {(time.perf_counter() - t) * 1000:.0f} ms", flush=True)
    except Exception as exc:  # noqa: BLE001
        print(f"   health after {tag}: NO ANSWER ({type(exc).__name__})", flush=True)


def run(name, users, seconds, job):
    """`users` workers repeat `job()` for `seconds`; job returns True when the answer was right."""
    times, errors = [], [0]
    stop = time.time() + seconds

    def worker(_):
        while time.time() < stop:
            t = time.perf_counter()
            try:
                good = job()
            except Exception:  # noqa: BLE001
                good = False
            times.append(time.perf_counter() - t)
            if not good:
                errors[0] += 1

    t0 = time.time()
    with ThreadPoolExecutor(users) as ex:
        list(ex.map(worker, range(users)))
    took = time.time() - t0
    n = len(times)
    q = statistics.quantiles(times, n=100) if n > 1 else [0] * 99
    print(f"{name:<44} users {users:>4} | {n / took:7.1f} req/s | median {statistics.median(times) * 1000:6.0f} ms"
          f" | 95% {q[94] * 1000:6.0f} ms | max {max(times) * 1000:6.0f} ms | errors {errors[0]}/{n}", flush=True)
    alive(f"{name} x{users}")
    return n / took, q[94]


def main():
    office = session()
    r = office.post(BASE + "/login", data={"username": "admin", "password": "Admin@12345"}, timeout=60)
    assert "Dashboard" in r.text, "admin login failed"
    phone = session()
    t = time.perf_counter()
    r = phone.post(HTTPS + "/m/login", data={"employee_code": "HO-0001", "pin": "4321"}, timeout=60)
    print(f"phone login (PIN check): {(time.perf_counter() - t) * 1000:.0f} ms", flush=True)
    assert "PUNCH" in r.text or "Mobile punch" in r.text, "phone login failed"
    tok = phone.get(HTTPS + "/m", headers={"User-Agent": "Android LailaPunch/load"}, timeout=60).text
    tok = tok.split('DEVICE_TOKEN = "', 1)[1].split('"', 1)[0]
    app = session()
    app.headers["Authorization"] = "Bearer " + tok
    emp = office.get(BASE + "/employees?q=HO-0001", timeout=60).text.split('/employees/', 1)[1].split('/', 1)[0]
    office.post(BASE + "/tracking/settings", data={"start": "00:00", "end": "23:59", "interval": "15", "keep": "90",
                                                   "days": list("0123456")}, timeout=60)
    office.post(BASE + "/tracking/employees", data={"shown": emp, "on": emp, "back": "/tracking"}, timeout=60)
    n_emp = office.get(BASE + "/health", timeout=60).json()
    print(f"server: {n_emp}", flush=True)

    print("\n--- phones (LAILA Punch app / mobile page) ---", flush=True)
    for users in (25, 100, 250, 400):
        run("app background sync (notices + tracking)", users, 15,
            lambda: app.get(HTTPS + "/m/api/sync", timeout=60).status_code == 200)
    for users in (50, 200):
        run("location from phones", users, 15,
            lambda: app.post(HTTPS + "/m/api/location", json={"lat": 23.8001, "lng": 90.4001, "accuracy": 10},
                             timeout=60).status_code == 200)
    for users in (25, 100):
        run("phone home screen (/m with notice board)", users, 15,
            lambda: phone.get(HTTPS + "/m", timeout=60).status_code == 200)

    print("\n--- office PCs ---", flush=True)
    pages = ["/", "/employees", "/attendance", "/notices", "/tracking", "/payroll"]
    k = [0]

    def office_page():
        k[0] += 1
        return office.get(BASE + pages[k[0] % len(pages)], timeout=60).status_code == 200
    for users in (10, 25, 50):
        run("office pages (dashboard, employees, ...)", users, 15, office_page)

    print("\n--- mixed: 300 phones syncing + 20 office users at once ---", flush=True)

    def mixed():
        k[0] += 1
        if k[0] % 16 == 0:
            return office.get(BASE + pages[k[0] % len(pages)], timeout=60).status_code == 200
        return app.get(HTTPS + "/m/api/sync", timeout=60).status_code == 200
    run("mixed load", 320, 20, mixed)
    office.post(BASE + "/tracking/employees", data={"shown": emp, "back": "/tracking"}, timeout=60)
    print("\nLOAD TEST DONE", flush=True)


if __name__ == "__main__":
    main()
