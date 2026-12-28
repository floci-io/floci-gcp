"""Soft delete and restore.

On by default in real GCS since 2024, so code written against production may rely on being able
to undo a delete. A deleted object leaves the live listing, appears under ``soft_deleted=True``
with soft/hard delete timestamps, and can be restored by generation.
"""

import pytest


RETENTION_SECONDS = 7 * 24 * 60 * 60


@pytest.fixture
def soft_delete_bucket(storage_client, unique_name):
    bucket = storage_client.create_bucket(
        storage_client.bucket(f"soft-delete-{unique_name}")
    )
    bucket.soft_delete_policy.retention_duration_seconds = RETENTION_SECONDS
    bucket.patch()
    yield bucket
    bucket.delete(force=True)


def test_bucket_reports_its_soft_delete_policy(storage_client, soft_delete_bucket):
    reloaded = storage_client.get_bucket(soft_delete_bucket.name)
    assert reloaded.soft_delete_policy.retention_duration_seconds == RETENTION_SECONDS


def test_deleted_object_leaves_live_listing_and_can_be_restored(
    storage_client, soft_delete_bucket
):
    payload = b"recoverable"
    blob = soft_delete_bucket.blob("restore-me.txt")
    blob.upload_from_string(payload)
    generation = blob.generation

    blob.delete()

    # Gone from the live view.
    assert soft_delete_bucket.get_blob("restore-me.txt") is None
    live = [b.name for b in storage_client.list_blobs(soft_delete_bucket)]
    assert "restore-me.txt" not in live

    # Still visible as soft deleted, with the retention window stamped on it.
    soft_deleted = [
        b
        for b in storage_client.list_blobs(soft_delete_bucket, soft_deleted=True)
        if b.name == "restore-me.txt"
    ]
    assert len(soft_deleted) == 1
    assert soft_deleted[0].soft_delete_time is not None
    assert soft_deleted[0].hard_delete_time is not None

    restored = soft_delete_bucket.restore_blob("restore-me.txt", generation=generation)
    assert restored.name == "restore-me.txt"
    # "A new generation is assigned and the metageneration is reset to 1", and the soft-deleted
    # version stays listed until its retention expires
    # (https://cloud.google.com/storage/docs/json_api/v1/objects/restore).
    assert restored.generation != generation
    assert restored.metageneration == 1
    still_soft_deleted = [
        b.generation
        for b in storage_client.list_blobs(soft_delete_bucket, soft_deleted=True)
        if b.name == "restore-me.txt"
    ]
    assert generation in still_soft_deleted

    # Back in the live view, with its bytes intact.
    live = [b.name for b in storage_client.list_blobs(soft_delete_bucket)]
    assert "restore-me.txt" in live
    assert soft_delete_bucket.blob("restore-me.txt").download_as_bytes() == payload


def test_delete_is_permanent_with_a_zero_retention(storage_client, unique_name):
    bucket = storage_client.bucket(f"hard-{unique_name}")
    bucket.soft_delete_policy.retention_duration_seconds = 0
    bucket = storage_client.create_bucket(bucket)
    try:
        blob = bucket.blob("gone.txt")
        blob.upload_from_string(b"x")
        blob.delete()

        assert list(storage_client.list_blobs(bucket, soft_deleted=True)) == []
    finally:
        bucket.delete(force=True)


def test_versioned_delete_by_name_keeps_a_noncurrent_version(storage_client, unique_name):
    bucket = storage_client.bucket(f"versioned-soft-{unique_name}")
    bucket.versioning_enabled = True
    bucket = storage_client.create_bucket(bucket)
    bucket.soft_delete_policy.retention_duration_seconds = RETENTION_SECONDS
    bucket.patch()
    try:
        blob = bucket.blob("kept.txt")
        blob.upload_from_string(b"kept")
        generation = blob.generation

        bucket.delete_blob("kept.txt")

        noncurrent = [
            b for b in storage_client.list_blobs(bucket, versions=True) if b.name == "kept.txt"
        ]
        assert [b.generation for b in noncurrent] == [generation]
        assert noncurrent[0].time_deleted is not None
        assert list(storage_client.list_blobs(bucket, soft_deleted=True)) == []

        bucket.delete_blob("kept.txt", generation=generation)

        soft_deleted = list(storage_client.list_blobs(bucket, soft_deleted=True))
        assert [(b.name, b.generation) for b in soft_deleted] == [("kept.txt", generation)]
    finally:
        bucket.delete(force=True)


def test_overwrite_soft_deletes_the_replaced_object(storage_client, soft_delete_bucket):
    blob = soft_delete_bucket.blob("overwritten.txt")
    blob.upload_from_string(b"first")
    replaced = blob.generation

    soft_delete_bucket.blob("overwritten.txt").upload_from_string(b"second")

    soft_deleted = [
        b
        for b in storage_client.list_blobs(soft_delete_bucket, soft_deleted=True)
        if b.name == "overwritten.txt"
    ]
    assert [b.generation for b in soft_deleted] == [replaced]

    soft_delete_bucket.restore_blob("overwritten.txt", generation=replaced)
    assert soft_delete_bucket.blob("overwritten.txt").download_as_bytes() == b"first"


def test_deleted_bucket_can_be_listed_and_restored(storage_client, unique_name):
    bucket = storage_client.create_bucket(f"restore-bucket-{unique_name}")
    name = bucket.name
    generation = bucket.generation
    assert generation is not None
    blob = bucket.blob("kept.txt")
    blob.upload_from_string(b"kept")
    blob_generation = blob.generation
    blob.delete()
    bucket.delete()

    assert storage_client.lookup_bucket(name) is None
    listed = [b for b in storage_client.list_buckets(soft_deleted=True) if b.name == name]
    assert [b.generation for b in listed] == [generation]
    soft_deleted = storage_client.get_bucket(name, generation=generation, soft_deleted=True)
    assert soft_deleted.soft_delete_time is not None
    assert soft_deleted.hard_delete_time is not None

    restored = storage_client.restore_bucket(name, generation=generation)
    try:
        assert restored.generation == generation
        assert restored.soft_delete_time is None
        assert restored.hard_delete_time is None
        assert list(storage_client.list_blobs(name)) == []

        restored.restore_blob("kept.txt", generation=blob_generation)
        assert restored.blob("kept.txt").download_as_bytes() == b"kept"
    finally:
        restored.delete(force=True)
