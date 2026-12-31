<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use DateTimeImmutable;
use Google\Cloud\Datastore\DatastoreClient;
use Google\Cloud\Datastore\Entity;
use Google\Cloud\Datastore\EntityInterface;
use Google\Cloud\Datastore\Key;
use Google\Cloud\Datastore\Query\Query;

/** Over gRPC only: the PHP client sends JSON over REST, and floci-gcp serves HTTP/protobuf. */
final class DatastoreTest extends CompatTestCase
{
    private DatastoreClient $datastore;
    private string $kind;

    protected function setUp(): void
    {
        $this->datastore = new DatastoreClient(['projectId' => self::projectId()]);
        $this->kind = self::uniqueName('PhpTask');
    }

    protected function tearDown(): void
    {
        $query = $this->datastore->query()->kind($this->kind)->keysOnly();
        foreach ($this->datastore->runQuery($query) as $entity) {
            $key = $entity->key();
            $this->assertNotNull($key);
            $this->datastore->delete($key);
        }
    }

    public function testEntityLifecycle(): void
    {
        $key = $this->datastore->key($this->kind, 'task');
        $properties = [
            'title' => 'Buy milk',
            'done' => false,
            'priority' => 4,
            'score' => 1.5,
            'due' => new DateTimeImmutable('2030-01-02T03:04:05.678900Z'),
            'tags' => ['home', 'food'],
            'owner' => ['name' => 'Ada'],
        ];
        $this->datastore->insert($this->datastore->entity($key, $properties));
        $stored = $this->lookup($key);
        $this->assertEquals($properties, $stored->get());

        $stored['done'] = true;
        $this->datastore->update($stored);
        $this->assertTrue($this->lookup($key)['done']);
        $this->datastore->delete($key);
        $this->assertNull($this->datastore->lookup($key));
    }

    public function testQueryFiltersAndSorts(): void
    {
        $this->insert(['a' => 3, 'b' => 1, 'c' => 3, 'd' => 2]);
        $query = fn () => $this->datastore->query()->kind($this->kind);

        $this->assertEqualsCanonicalizing(['a', 'c'], $this->fetch($query()->filter('priority', '=', 3)));
        $this->assertSame(['d', 'a'], $this->fetch($query()->filter('priority', '>', 1)->order('priority')->limit(2)));
        $this->assertSame(['a', 'c', 'd', 'b'], $this->fetch($query()->order('priority', Query::ORDER_DESCENDING)));
    }

    public function testRolledBackTransactionWritesNothing(): void
    {
        $this->insert(['task' => 1]);
        $key = $this->datastore->key($this->kind, 'task');

        foreach (['rollback' => 1, 'commit' => 2] as $end => $expected) {
            $transaction = $this->datastore->transaction();
            $task = $transaction->lookup($key);
            $this->assertInstanceOf(Entity::class, $task);
            $task['priority'] = 2;
            $transaction->update($task);
            $transaction->$end();
            $this->assertSame($expected, $this->lookup($key)['priority'], $end);
        }
    }

    public function testAllocatedIdsDiffer(): void
    {
        $keys = $this->datastore->allocateIds($this->datastore->keys($this->kind, ['number' => 2]));

        $this->assertNotNull($keys[0]->pathEndIdentifier());
        $this->assertNotSame($keys[0]->pathEndIdentifier(), $keys[1]->pathEndIdentifier());
    }

    /** @return list<int|string|null> the names of the entities */
    private function fetch(Query $query): array
    {
        return array_map(
            fn (EntityInterface $entity) => $entity->key()?->pathEndIdentifier(),
            iterator_to_array($this->datastore->runQuery($query), false),
        );
    }

    private function lookup(Key $key): Entity
    {
        $entity = $this->datastore->lookup($key);
        $this->assertInstanceOf(Entity::class, $entity);
        return $entity;
    }

    /** @param array<string, int> $priorities by the name of the entity */
    private function insert(array $priorities): void
    {
        $this->datastore->insertBatch(array_map(
            fn (string $name, int $priority) => $this->datastore->entity(
                $this->datastore->key($this->kind, $name),
                ['priority' => $priority],
            ),
            array_keys($priorities),
            $priorities,
        ));
    }
}
