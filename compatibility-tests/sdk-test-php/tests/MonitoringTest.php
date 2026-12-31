<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Api\Metric;
use Google\Api\MetricDescriptor\MetricKind;
use Google\Api\MetricDescriptor\ValueType;
use Google\Api\MonitoredResource;
use Google\Cloud\Monitoring\V3\Client\MetricServiceClient;
use Google\Cloud\Monitoring\V3\CreateTimeSeriesRequest;
use Google\Cloud\Monitoring\V3\ListTimeSeriesRequest;
use Google\Cloud\Monitoring\V3\Point;
use Google\Cloud\Monitoring\V3\TimeInterval;
use Google\Cloud\Monitoring\V3\TimeSeries;
use Google\Cloud\Monitoring\V3\TypedValue;
use Google\Protobuf\Timestamp;
use PHPUnit\Framework\Attributes\DataProvider;

final class MonitoringTest extends CompatTestCase
{
    #[DataProvider('transports')]
    public function testWrittenPointsAreListedByLabel(string $transport): void
    {
        $client = new MetricServiceClient(self::emulatorOptions($transport));
        $project = MetricServiceClient::projectName(self::projectId());
        $type = 'custom.googleapis.com/' . self::uniqueName('php');
        $now = time();
        foreach (['a' => 1.5, 'b' => 2.5] as $label => $value) {
            $client->createTimeSeries(new CreateTimeSeriesRequest([
                'name' => $project,
                'time_series' => [new TimeSeries([
                    'metric' => new Metric(['type' => $type, 'labels' => ['name' => $label]]),
                    'resource' => new MonitoredResource(['type' => 'global']),
                    'metric_kind' => MetricKind::GAUGE,
                    'value_type' => ValueType::DOUBLE,
                    'points' => [new Point([
                        'interval' => new TimeInterval(['end_time' => new Timestamp(['seconds' => $now])]),
                        'value' => new TypedValue(['double_value' => $value]),
                    ])],
                ])],
            ]));
        }

        $list = $client->listTimeSeries(new ListTimeSeriesRequest([
            'name' => $project,
            'filter' => "metric.type = \"$type\" AND metric.labels.name = \"b\"",
            'interval' => new TimeInterval([
                'start_time' => new Timestamp(['seconds' => $now - 60]),
                'end_time' => new Timestamp(['seconds' => $now + 60]),
            ]),
        ]));

        $values = [];
        foreach ($list->iterateAllElements() as $series) {
            $this->assertInstanceOf(TimeSeries::class, $series);
            foreach ($series->getPoints() as $point) {
                $values[] = $point->getValue()?->getDoubleValue();
            }
        }
        $this->assertSame([2.5], $values);
    }
}
