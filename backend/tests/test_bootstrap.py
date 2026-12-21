"""Startup on an empty database with several workers at once (what Render does on a fresh Postgres)."""
import threading
import uuid

from sqlalchemy import create_engine, text

from app.db import engine
from app.schema import bootstrap


def test_concurrent_bootstrap_on_empty_database():
    name = f"sawari_boot_{uuid.uuid4().hex[:8]}"
    admin = engine.execution_options(isolation_level="AUTOCOMMIT")
    with admin.connect() as conn:
        conn.execute(text(f'CREATE DATABASE "{name}"'))
    fresh = create_engine(engine.url.set(database=name))
    try:
        workers = 4
        barrier = threading.Barrier(workers)
        errors = []

        def run():
            barrier.wait()  # start every bootstrap at the same moment
            try:
                bootstrap(fresh)
            except Exception as e:  # noqa: BLE001
                errors.append(e)

        threads = [threading.Thread(target=run) for _ in range(workers)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()

        assert errors == []
        with fresh.connect() as conn:
            assert conn.scalar(text("SELECT count(*) FROM cars")) == 24  # seeded exactly once
            assert conn.scalar(text("SELECT count(*) FROM pg_constraint WHERE conname = 'bookings_no_overlap'")) == 1
            assert conn.scalar(text("SELECT to_regclass('booking_photos') IS NOT NULL"))
    finally:
        fresh.dispose()
        with admin.connect() as conn:
            conn.execute(text(f'DROP DATABASE IF EXISTS "{name}" WITH (FORCE)'))
