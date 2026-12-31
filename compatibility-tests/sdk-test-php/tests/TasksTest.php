<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Tasks\V2\Client\CloudTasksClient;
use Google\Cloud\Tasks\V2\CreateQueueRequest;
use Google\Cloud\Tasks\V2\CreateTaskRequest;
use Google\Cloud\Tasks\V2\DeleteQueueRequest;
use Google\Cloud\Tasks\V2\DeleteTaskRequest;
use Google\Cloud\Tasks\V2\GetQueueRequest;
use Google\Cloud\Tasks\V2\HttpMethod;
use Google\Cloud\Tasks\V2\HttpRequest;
use Google\Cloud\Tasks\V2\ListTasksRequest;
use Google\Cloud\Tasks\V2\PauseQueueRequest;
use Google\Cloud\Tasks\V2\Queue;
use Google\Cloud\Tasks\V2\Queue\State;
use Google\Cloud\Tasks\V2\Task;
use Google\Cloud\Tasks\V2\Task\View;
use Google\Protobuf\Timestamp;
use PHPUnit\Framework\Attributes\DataProvider;

final class TasksTest extends CompatTestCase
{
    #[DataProvider('transports')]
    public function testQueueWithATask(string $transport): void
    {
        $client = new CloudTasksClient(self::emulatorOptions($transport));
        $parent = CloudTasksClient::locationName(self::projectId(), 'us-central1');
        $queue = "$parent/queues/" . self::uniqueName('php-queue');
        $created = $client->createQueue(new CreateQueueRequest([
            'parent' => $parent,
            'queue' => new Queue(['name' => $queue]),
        ]));
        $this->assertSame(State::RUNNING, $created->getState());

        $task = $client->createTask(new CreateTaskRequest([
            'parent' => $queue,
            'response_view' => View::FULL,
            'task' => new Task([
                'schedule_time' => new Timestamp(['seconds' => time() + 3600]),
                'http_request' => new HttpRequest([
                    'url' => 'https://example.com/work',
                    'http_method' => HttpMethod::PUT,
                    'headers' => ['X-Source' => 'php'],
                    'body' => "\x00\xffbody",
                ]),
            ]),
        ]));
        $request = $task->getHttpRequest();
        $this->assertSame(HttpMethod::PUT, $request?->getHttpMethod());
        $this->assertSame("\x00\xffbody", $request->getBody());
        $list = new ListTasksRequest(['parent' => $queue]);
        $this->assertSame([$task->getName()], $this->names($client->listTasks($list)));

        $client->deleteTask(new DeleteTaskRequest(['name' => $task->getName()]));
        $this->assertSame([], $this->names($client->listTasks($list)));
        $this->assertSame(State::PAUSED, $client->pauseQueue(new PauseQueueRequest(['name' => $queue]))->getState());
        $client->deleteQueue(new DeleteQueueRequest(['name' => $queue]));
        $this->assertStatus('NOT_FOUND', fn () => $client->getQueue(new GetQueueRequest(['name' => $queue])));
    }
}
