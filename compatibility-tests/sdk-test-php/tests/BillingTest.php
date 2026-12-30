<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Billing\Budgets\V1\Budget;
use Google\Cloud\Billing\Budgets\V1\BudgetAmount;
use Google\Cloud\Billing\Budgets\V1\Client\BudgetServiceClient;
use Google\Cloud\Billing\Budgets\V1\CreateBudgetRequest;
use Google\Cloud\Billing\Budgets\V1\DeleteBudgetRequest;
use Google\Cloud\Billing\Budgets\V1\GetBudgetRequest;
use Google\Cloud\Billing\Budgets\V1\ListBudgetsRequest;
use Google\Cloud\Billing\Budgets\V1\ThresholdRule;
use Google\Cloud\Billing\V1\Client\CloudBillingClient;
use Google\Cloud\Billing\V1\GetProjectBillingInfoRequest;
use Google\Cloud\Billing\V1\ProjectBillingInfo;
use Google\Cloud\Billing\V1\UpdateProjectBillingInfoRequest;
use Google\Type\Money;

final class BillingTest extends CompatTestCase
{
    private const string ACCOUNT = 'billingAccounts/012345-567890-ABCDEF';

    public function testProjectIsLinkedToABillingAccount(): void
    {
        $client = new CloudBillingClient(self::emulatorOptions('rest'));
        $project = 'projects/' . self::uniqueName('php-billing');

        $client->updateProjectBillingInfo(new UpdateProjectBillingInfoRequest([
            'name' => $project,
            'project_billing_info' => new ProjectBillingInfo(['billing_account_name' => self::ACCOUNT]),
        ]));

        $info = $client->getProjectBillingInfo(new GetProjectBillingInfoRequest(['name' => $project]));
        $this->assertSame(self::ACCOUNT, $info->getBillingAccountName());
        $this->assertTrue($info->getBillingEnabled());
    }

    public function testBudgetLifecycle(): void
    {
        $client = new BudgetServiceClient(self::emulatorOptions('rest'));
        $name = $client->createBudget(new CreateBudgetRequest([
            'parent' => self::ACCOUNT,
            'budget' => new Budget([
                'display_name' => 'php',
                'amount' => new BudgetAmount([
                    'specified_amount' => new Money(['currency_code' => 'USD', 'units' => 100]),
                ]),
                'threshold_rules' => [new ThresholdRule(['threshold_percent' => 0.5])],
            ]),
        ]))->getName();

        $get = new GetBudgetRequest(['name' => $name]);
        $budget = $client->getBudget($get);
        $this->assertSame(100, $budget->getAmount()?->getSpecifiedAmount()?->getUnits());
        $this->assertCount(1, $budget->getThresholdRules());
        $list = $client->listBudgets(new ListBudgetsRequest(['parent' => self::ACCOUNT]));
        $this->assertContains($name, $this->names($list));

        $client->deleteBudget(new DeleteBudgetRequest(['name' => $name]));
        $this->assertStatus('NOT_FOUND', fn () => $client->getBudget($get));
    }
}
