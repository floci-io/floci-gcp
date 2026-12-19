"""Cloud Bigtable integration tests using google-cloud-bigtable."""

import pytest
from google.api_core import exceptions
from google.cloud.bigtable.data import ReadRowsQuery, RowMutationEntry, RowRange, SetCell
from google.cloud.bigtable.data.row_filters import CellsColumnLimitFilter


INSTANCE = "python-compat"


@pytest.fixture
def table(bigtable_admin_client, bigtable_data_client, unique_name):
    admin_table = bigtable_admin_client.instance(INSTANCE).table(unique_name)
    admin_table.create(column_families={"cf": None})
    yield bigtable_data_client.get_table(INSTANCE, unique_name)
    admin_table.delete()


def _set(qualifier, value, timestamp_micros=1000):
    return SetCell("cf", qualifier, value, timestamp_micros)


def test_rows_round_trip(table):
    table.bulk_mutate_rows([
        RowMutationEntry(b"r1", [_set(b"q", b"old", 1000), _set(b"q", b"new", 2000)]),
        RowMutationEntry(b"r2", [_set(b"q", b"v")]),
        RowMutationEntry(b"r3", [_set(b"q", b"v")]),
    ])

    latest = table.read_row(b"r1", row_filter=CellsColumnLimitFilter(1))
    assert [cell.value for cell in latest.cells] == [b"new"]
    assert [row.row_key for row in table.read_rows(ReadRowsQuery(row_ranges=RowRange(start_key=b"r2")))] \
        == [b"r2", b"r3"]
    samples = table.sample_row_keys()
    assert samples[-1][0] == b""


def test_unknown_family_fails_the_write(table):
    with pytest.raises(exceptions.NotFound):
        table.mutate_row(b"r1", SetCell("nope", b"q", b"v", 1000))


def test_reads_rows_that_span_many_responses(table):
    # The client takes the first chunk of every response as the start of a row, so no row may span two responses.
    entries = [RowMutationEntry(f"k{i:04d}".encode(), [_set(q, b"v" * 1000) for q in (b"x", b"y", b"z")])
               for i in range(3000)]
    for start in range(0, len(entries), 500):
        table.bulk_mutate_rows(entries[start:start + 500])

    assert len(table.read_rows(ReadRowsQuery())) == 3000
    assert len(table.read_rows(ReadRowsQuery(limit=900))) == 900


def test_reads_a_row_larger_than_a_response_after_a_small_one(table):
    table.mutate_row(b"r1", _set(b"q", b"v"))
    table.mutate_row(b"r2", _set(b"q", b"x" * 2_500_000))

    rows = table.read_rows(ReadRowsQuery(row_keys=[b"r1", b"r2"]))

    assert [(row.row_key, len(row.cells[0].value)) for row in rows] == [(b"r1", 1), (b"r2", 2_500_000)]
