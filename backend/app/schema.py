"""Schema bootstrap, including the exclusion constraint that makes double-booking impossible."""
from sqlalchemy import Engine, text
from sqlalchemy.orm import Session

from .db import Base, engine
from . import models  # noqa: F401  (register tables)
from .seed import seed_cars

EXCLUSION_DDL = """
ALTER TABLE bookings ADD CONSTRAINT bookings_no_overlap
EXCLUDE USING gist (car_id WITH =, tstzrange(start_time, end_time, '[)') WITH &&)
WHERE (status = 'confirmed')
"""


def init_schema(bind: Engine | None = None) -> None:
    with (bind or engine).begin() as conn:
        # Serialize concurrent bootstraps (the Docker image starts 2 workers). The lock must come first:
        # even CREATE EXTENSION IF NOT EXISTS fails with a unique violation when two sessions race on a new DB.
        conn.execute(text("SELECT pg_advisory_xact_lock(727274)"))
        conn.execute(text("CREATE EXTENSION IF NOT EXISTS btree_gist"))
        Base.metadata.create_all(conn)
        exists = conn.execute(
            text("SELECT 1 FROM pg_constraint WHERE conname = 'bookings_no_overlap'")
        ).first()
        if not exists:
            conn.execute(text(EXCLUSION_DDL))


def bootstrap(bind: Engine | None = None) -> None:
    """Schema, then the car catalogue. Safe to run from several processes at once on an empty database."""
    init_schema(bind)
    with Session(bind or engine) as db:
        # Held until seed_cars commits (or the session closes), so only one worker sees an empty table.
        db.execute(text("SELECT pg_advisory_xact_lock(727275)"))
        seed_cars(db)
