<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\ApiCore\InsecureCredentialsWrapper;
use Google\Cloud\Bigtable\Admin\V2\Client\BigtableTableAdminClient;
use Google\Cloud\Bigtable\Admin\V2\ColumnFamily;
use Google\Cloud\Bigtable\Admin\V2\CreateTableRequest;
use Google\Cloud\Bigtable\Admin\V2\DeleteTableRequest;
use Google\Cloud\Bigtable\Admin\V2\Table as AdminTable;
use Google\Cloud\Bigtable\BigtableClient;
use Google\Cloud\Bigtable\Filter;
use Google\Cloud\Bigtable\Mutations;
use Google\Cloud\Bigtable\ReadModifyWriteRowRules;
use Google\Cloud\Bigtable\Table;

/** Over gRPC only: Bigtable has no REST API for data. */
final class BigtableTest extends CompatTestCase
{
    private BigtableTableAdminClient $admin;
    private string $tableName;
    private Table $table;

    protected function setUp(): void
    {
        $this->admin = new BigtableTableAdminClient(self::emulatorOptions('grpc'));
        $id = self::uniqueName('php-table');
        $this->tableName = $this->admin->createTable(new CreateTableRequest([
            'parent' => BigtableTableAdminClient::instanceName(self::projectId(), 'php'),
            'table_id' => $id,
            'table' => new AdminTable(['column_families' => ['cf' => new ColumnFamily()]]),
        ]))->getName();
        $client = new BigtableClient(self::emulatorOptions('grpc') + [
            'projectId' => self::projectId(),
            'credentials' => new InsecureCredentialsWrapper(),
        ]);
        $this->table = $client->table('php', $id);
    }

    protected function tearDown(): void
    {
        $this->admin->deleteTable(new DeleteTableRequest(['name' => $this->tableName]));
    }

    public function testRowsAreReadByRangeAndFilter(): void
    {
        $this->table->mutateRows([
            'user#1' => (new Mutations())->upsert('cf', 'name', 'Ada', 1000)->upsert('cf', 'age', '36', 1000),
            'user#2' => (new Mutations())->upsert('cf', 'name', "\x00\xff", 1000),
            'visit#1' => (new Mutations())->upsert('cf', 'name', 'other', 1000),
        ]);

        $users = $this->table->readRows([
            'rowRanges' => [['startKeyClosed' => 'user#', 'endKeyOpen' => 'user$']],
            'filter' => Filter::qualifier()->exactMatch('name'),
        ]);

        $name = fn (string $value) => ['cf' => ['name' => [['value' => $value, 'labels' => '', 'timeStamp' => 1000]]]];
        $this->assertEquals(['user#1' => $name('Ada'), 'user#2' => $name("\x00\xff")], iterator_to_array($users));
    }

    public function testConditionalAndAtomicChanges(): void
    {
        $this->table->mutateRow('counter', (new Mutations())->upsert('cf', 'state', 'new', 1000));
        $change = [
            'predicateFilter' => Filter::value()->exactMatch('new'),
            'trueMutations' => (new Mutations())->deleteFromColumn('cf', 'state')->upsert('cf', 'state', 'used', 2000),
        ];

        $this->assertTrue($this->table->checkAndMutateRow('counter', $change));
        $this->assertFalse($this->table->checkAndMutateRow('counter', $change));
        $rules = (new ReadModifyWriteRowRules())->append('cf', 'state', ' twice');
        $row = $this->table->readModifyWriteRow('counter', $rules);
        $this->assertSame('used twice', $row['cf']['state'][0]['value']);
        $this->assertNull($this->table->readRow('missing'));
    }
}
