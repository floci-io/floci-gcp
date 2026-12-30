<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Scheduler\V1\Client\CloudSchedulerClient;
use Google\Cloud\Scheduler\V1\CreateJobRequest;
use Google\Cloud\Scheduler\V1\DeleteJobRequest;
use Google\Cloud\Scheduler\V1\GetJobRequest;
use Google\Cloud\Scheduler\V1\Job;
use Google\Cloud\Scheduler\V1\Job\State;
use Google\Cloud\Scheduler\V1\ListJobsRequest;
use Google\Cloud\Scheduler\V1\PauseJobRequest;
use Google\Cloud\Scheduler\V1\PubsubTarget;
use Google\Cloud\Scheduler\V1\ResumeJobRequest;
use PHPUnit\Framework\Attributes\DataProvider;

final class SchedulerTest extends CompatTestCase
{
    #[DataProvider('transports')]
    public function testJobLifecycle(string $transport): void
    {
        $client = new CloudSchedulerClient(self::emulatorOptions($transport));
        $parent = CloudSchedulerClient::locationName(self::projectId(), 'us-central1');
        $name = "$parent/jobs/" . self::uniqueName('php-job');

        $job = $client->createJob(new CreateJobRequest([
            'parent' => $parent,
            'job' => new Job([
                'name' => $name,
                'schedule' => '0 9 * * 1',
                'time_zone' => 'Europe/Paris',
                'pubsub_target' => new PubsubTarget([
                    'topic_name' => 'projects/' . self::projectId() . '/topics/php',
                    'data' => "\x00\xffdata",
                ]),
            ]),
        ]));
        $this->assertSame(State::ENABLED, $job->getState());
        $this->assertSame("\x00\xffdata", $job->getPubsubTarget()?->getData());
        $list = $client->listJobs(new ListJobsRequest(['parent' => $parent]));
        $this->assertContains($name, $this->names($list));

        $this->assertSame(State::PAUSED, $client->pauseJob(new PauseJobRequest(['name' => $name]))->getState());
        $this->assertSame(State::ENABLED, $client->resumeJob(new ResumeJobRequest(['name' => $name]))->getState());
        $client->deleteJob(new DeleteJobRequest(['name' => $name]));
        $this->assertStatus('NOT_FOUND', fn () => $client->getJob(new GetJobRequest(['name' => $name])));
    }
}
