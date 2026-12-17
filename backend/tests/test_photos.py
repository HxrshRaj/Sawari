from datetime import datetime, timedelta, timezone

from app.config import settings

JPEG = b"\xff\xd8\xff\xe0" + b"\x00" * 200 + b"\xff\xd9"
PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 100


def _booking(client, headers, car_id=1):
    start = (datetime.now(timezone.utc) + timedelta(hours=2)).replace(microsecond=0)
    r = client.post("/bookings", headers=headers, json={
        "car_id": car_id, "start_time": start.isoformat(), "end_time": (start + timedelta(hours=2)).isoformat()})
    assert r.status_code == 201, r.text
    return r.json()["id"]


def _upload(client, headers, booking_id, data=JPEG, name="pickup.jpg", sharpness="123.5"):
    form = {} if sharpness is None else {"sharpness": sharpness}
    return client.post(f"/bookings/{booking_id}/photos", headers=headers,
                       files={"file": (name, data, "application/octet-stream")}, data=form)


def test_upload_list_and_download(client, make_user):
    h = make_user()
    b = _booking(client, h)
    r = _upload(client, h, b)
    assert r.status_code == 201, r.text
    photo = r.json()
    assert photo["booking_id"] == b and photo["content_type"] == "image/jpeg"
    assert photo["size_bytes"] == len(JPEG) and photo["sharpness"] == 123.5
    assert _upload(client, h, b, data=PNG, name="p.png", sharpness=None).json()["content_type"] == "image/png"

    listed = client.get(f"/bookings/{b}/photos", headers=h).json()
    assert [p["id"] for p in listed] == [photo["id"], photo["id"] + 1]
    assert listed[1]["sharpness"] is None
    raw = client.get(f"/bookings/{b}/photos/{photo['id']}", headers=h)
    assert raw.status_code == 200 and raw.content == JPEG and raw.headers["content-type"] == "image/jpeg"


def test_photos_are_private_to_the_booking_owner(client, make_user):
    owner, other = make_user("o@example.com"), make_user("x@example.com")
    b = _booking(client, owner)
    pid = _upload(client, owner, b).json()["id"]
    assert _upload(client, other, b).status_code == 404
    assert client.get(f"/bookings/{b}/photos", headers=other).status_code == 404
    assert client.get(f"/bookings/{b}/photos/{pid}", headers=other).status_code == 404
    assert client.get(f"/bookings/{b}/photos").status_code == 401
    assert client.get(f"/bookings/{b}/photos/999999", headers=owner).status_code == 404


def test_rejects_non_images_oversize_and_bad_scores(client, make_user):
    h = make_user()
    b = _booking(client, h)
    assert _upload(client, h, b, data=b"GIF89a....").status_code == 415
    assert _upload(client, h, b, data=b"").status_code == 415
    big = b"\xff\xd8\xff" + b"\x00" * settings.max_photo_bytes
    assert _upload(client, h, b, data=big).status_code == 413
    assert _upload(client, h, b, sharpness="-1").status_code == 422
    assert _upload(client, h, b, sharpness="abc").status_code == 422
    assert client.get(f"/bookings/{b}/photos", headers=h).json() == []


def test_cancelled_bookings_and_photo_limit(client, make_user):
    h = make_user()
    b = _booking(client, h)
    for _ in range(settings.max_photos_per_booking):
        assert _upload(client, h, b).status_code == 201
    assert _upload(client, h, b).status_code == 409
    b2 = _booking(client, h, car_id=2)
    assert client.post(f"/bookings/{b2}/cancel", headers=h).status_code == 200
    assert _upload(client, h, b2).status_code == 409
