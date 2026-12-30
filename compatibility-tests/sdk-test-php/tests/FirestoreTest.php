<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Firestore\CollectionReference;
use Google\Cloud\Firestore\DocumentSnapshot;
use Google\Cloud\Firestore\FieldValue;
use Google\Cloud\Firestore\FirestoreClient;
use Google\Cloud\Firestore\Transaction;

/** Over gRPC only: floci-gcp serves no REST for Firestore. */
final class FirestoreTest extends CompatTestCase
{
    private FirestoreClient $firestore;
    private CollectionReference $people;

    protected function setUp(): void
    {
        $this->firestore = new FirestoreClient(['projectId' => self::projectId()]);
        $this->people = $this->firestore->collection(self::uniqueName('php-people'));
    }

    protected function tearDown(): void
    {
        foreach ($this->people->documents() as $document) {
            $document->reference()->delete();
        }
    }

    public function testDocumentLifecycle(): void
    {
        $ada = $this->people->document('ada');
        $ada->set(['name' => 'Ada', 'visits' => 1, 'address' => ['city' => 'London'], 'tags' => ['a', 'b']]);
        $ada->update([
            ['path' => 'address.city', 'value' => 'Paris'],
            ['path' => 'visits', 'value' => FieldValue::increment(2)],
        ]);

        $this->assertEquals(
            ['name' => 'Ada', 'visits' => 3, 'address' => ['city' => 'Paris'], 'tags' => ['a', 'b']],
            $ada->snapshot()->data(),
        );
        $ada->delete();
        $this->assertFalse($ada->snapshot()->exists());
    }

    public function testQueryFiltersOrdersAndCounts(): void
    {
        $writer = $this->firestore->bulkWriter();
        foreach (['ada' => 36, 'bob' => 17, 'cyd' => 52, 'dee' => 20] as $name => $age) {
            $writer->set($this->people->document($name), ['age' => $age]);
        }
        $writer->flush();

        $adults = $this->people->where('age', '>=', 18);
        $this->assertSame(3, $adults->count());
        $oldest = $adults->orderBy('age', 'DESC')->limit(2)->documents()->rows();
        $this->assertSame(['cyd', 'ada'], array_map(fn (DocumentSnapshot $row) => $row->id(), $oldest));
    }

    public function testTransactionWritesWhatItRead(): void
    {
        $counter = $this->people->document('counter');
        $counter->set(['value' => 41]);

        $result = $this->firestore->runTransaction(function (Transaction $transaction) use ($counter) {
            $value = $transaction->snapshot($counter)['value'];
            $this->assertIsInt($value);
            $transaction->update($counter, [['path' => 'value', 'value' => $value + 1]]);
            return $value + 1;
        });

        $this->assertSame(42, $result);
        $this->assertSame(42, $counter->snapshot()['value']);
    }
}
