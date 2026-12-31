<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Auth\Credentials\InsecureCredentials;
use Google\Cloud\Core\Exception\NotFoundException;
use Google\Cloud\Storage\Bucket;
use Google\Cloud\Storage\StorageClient;
use Google\Cloud\Storage\StorageObject;

final class StorageTest extends CompatTestCase
{
    private StorageClient $storage;
    private Bucket $bucket;

    protected function setUp(): void
    {
        $this->storage = new StorageClient([
            'projectId' => self::projectId(),
            'apiEndpoint' => self::endpoint(),
            'credentialsFetcher' => new InsecureCredentials(),
        ]);
        $this->bucket = $this->storage->createBucket(self::uniqueName('php-storage'));
    }

    protected function tearDown(): void
    {
        foreach ($this->bucket->objects() as $object) {
            $object->delete();
        }
        $this->bucket->delete();
    }

    public function testBytesAndMetadataRoundTrip(): void
    {
        $bytes = "\x00\xffbinary\r\n" . random_bytes(1024);
        $this->bucket->upload($bytes, [
            'name' => 'dir/data.bin',
            'metadata' => ['contentType' => 'application/x-custom', 'metadata' => ['purpose' => 'contract']],
        ]);

        $object = $this->bucket->object('dir/data.bin');
        $this->assertSame($bytes, $object->downloadAsString());
        $this->assertSame((string) strlen($bytes), $object->info()['size']);
        $this->assertSame('application/x-custom', $object->info()['contentType']);
        $this->assertSame(['purpose' => 'contract'], $object->info()['metadata']);
    }

    public function testResumableUploadInChunksAndRangedDownload(): void
    {
        $chunk = 256 * 1024;
        $bytes = random_bytes(3 * $chunk + 7);
        $this->bucket->getResumableUploader($bytes, ['name' => 'chunked', 'chunkSize' => $chunk])->upload();

        $object = $this->bucket->object('chunked');
        $this->assertTrue($bytes === $object->downloadAsString(), 'the downloaded bytes differ');
        $range = ['restOptions' => ['headers' => ['Range' => 'bytes=5-25']]];
        $this->assertSame(substr($bytes, 5, 21), $object->downloadAsString($range));
    }

    public function testListingFollowsPagesWithinAPrefix(): void
    {
        foreach (['logs/a', 'logs/b', 'logs/c', 'other/d'] as $name) {
            $this->bucket->upload('x', ['name' => $name]);
        }

        $objects = $this->bucket->objects(['prefix' => 'logs/', 'maxResults' => 1]);
        $names = array_map(fn (StorageObject $object) => $object->name(), iterator_to_array($objects, false));
        $this->assertSame(['logs/a', 'logs/b', 'logs/c'], $names);
    }

    public function testCopiedObjectOutlivesItsSource(): void
    {
        $source = $this->bucket->upload('content', ['name' => 'source']);
        $copy = $source->copy($this->bucket, ['name' => 'copy']);
        $source->delete();

        $this->assertFalse($source->exists());
        $this->assertSame('content', $copy->downloadAsString());
        $this->expectException(NotFoundException::class);
        $source->downloadAsString();
    }

    public function testFileFunctionsWorkOnGsPaths(): void
    {
        $this->storage->registerStreamWrapper();
        try {
            $directory = 'gs://' . $this->bucket->name() . '/notes';
            file_put_contents("$directory/draft.txt", 'hello');
            rename("$directory/draft.txt", "$directory/final.txt");

            $this->assertSame('hello', file_get_contents("$directory/final.txt"));
            $this->assertSame(5, filesize("$directory/final.txt"));
            $this->assertFalse(file_exists("$directory/draft.txt"));
            $this->assertSame(['final.txt'], scandir($directory));
        } finally {
            $this->storage->unregisterStreamWrapper();
        }
    }
}
