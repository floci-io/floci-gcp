<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Auth\Credentials\InsecureCredentials;
use Google\Cloud\BigQuery\BigQueryClient;
use Google\Cloud\BigQuery\Dataset;
use Google\Cloud\BigQuery\Table;
use Google\Cloud\Storage\StorageClient;

final class BigQueryTest extends CompatTestCase
{
    private BigQueryClient $bigQuery;
    private Dataset $dataset;
    private Table $people;

    protected function setUp(): void
    {
        $this->bigQuery = new BigQueryClient([
            'projectId' => self::projectId(),
            'apiEndpoint' => self::endpoint(),
            'credentialsFetcher' => new InsecureCredentials(),
        ]);
        $this->dataset = $this->bigQuery->createDataset(str_replace('-', '_', self::uniqueName('php')));
        $this->people = $this->dataset->createTable('people', ['schema' => ['fields' => [
            ['name' => 'name', 'type' => 'STRING'],
            ['name' => 'age', 'type' => 'INTEGER'],
        ]]]);
    }

    protected function tearDown(): void
    {
        $this->dataset->delete(['deleteContents' => true]);
    }

    public function testInsertedRowsAreQueriedWithParameters(): void
    {
        $inserted = $this->people->insertRows([
            ['data' => ['name' => 'Ada', 'age' => 36]],
            ['data' => ['name' => 'Bob', 'age' => 17]],
            ['data' => ['name' => 'Cyd', 'age' => null]],
        ]);
        $this->assertTrue($inserted->isSuccessful());

        $sql = "SELECT name, age + 1 AS next FROM `{$this->dataset->id()}.people` WHERE age >= @age";
        $results = $this->bigQuery->runQuery($this->bigQuery->query($sql)->parameters(['age' => 18]));

        $this->assertSame([['name' => 'Ada', 'next' => 37]], iterator_to_array($results->rows(), false));
    }

    /** The client sends a direct upload without an uploadType. */
    public function testDataIsLoadedWithADirectUpload(): void
    {
        $this->people->runJob($this->people->load("Ada,36\nBob,17\n")->sourceFormat('CSV'));

        $this->assertEqualsCanonicalizing(
            [['name' => 'Ada', 'age' => 36], ['name' => 'Bob', 'age' => 17]],
            iterator_to_array($this->people->rows(), false),
        );
    }

    public function testFileInCloudStorageIsLoaded(): void
    {
        $storage = new StorageClient([
            'projectId' => self::projectId(),
            'apiEndpoint' => self::endpoint(),
            'credentialsFetcher' => new InsecureCredentials(),
        ]);
        $bucket = $storage->createBucket(self::uniqueName('php-bigquery'));
        $file = $bucket->upload("Ada,36\nBob,17\n", ['name' => 'people.csv']);
        try {
            $this->people->runJob($this->people->loadFromStorage($file)->sourceFormat('CSV'));

            $this->assertEqualsCanonicalizing(
                [['name' => 'Ada', 'age' => 36], ['name' => 'Bob', 'age' => 17]],
                iterator_to_array($this->people->rows(), false),
            );
        } finally {
            $file->delete();
            $bucket->delete();
        }
    }
}
