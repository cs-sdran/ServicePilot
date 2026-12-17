import { test, expect } from '@playwright/test'

test.beforeEach(async ({ page }) => {
  await page.goto('/')
  await page.getByLabel('演示访问码').fill(process.env.SERVICEPILOT_DEMO_ACCESS_CODE)
  await page.getByRole('button', { name: '进入工作台' }).click()
  await expect(page.getByRole('heading', { name: '客户咨询' })).toBeVisible()
})

for (const [title, values, change] of [
  ['商品管理', ['SP-TEST-901', '无线键盘', 'DEMO-KB'], '升级键盘'],
  ['订单管理', ['SP-TEST-902', '81', '2'], '82'],
  ['客户管理', ['TEST-C-903', '来访客户'], '李先生'],
  ['保修规则', ['W-QA', 'DEMO-14', '12', '1', '2025-01-01'], 'DEMO-15'],
  ['退款政策', ['R-QA', 'DEMO-14', '7', '1', '2025-01-01'], 'DEMO-15'],
  ['知识库管理', ['K-QA', '鼠标排查', '故障案例', 'DEMO-MOUSE', '检查接口'], '鼠标故障排查'],
]) {
  test(title + ' · 分页、校验、筛选与模拟增删改', async ({ page }) => {
    await page.getByRole('navigation').getByRole('button', { name: title }).click()
    if (['商品管理', '订单管理', '客户管理'].includes(title)) {
      await expect(page.getByText('Java 数据')).toBeVisible()
      await expect(page.locator('tbody tr').first()).toBeVisible()
      await page.getByText('进入模拟区').click()
    }
    await expect(page.locator('tbody tr')).toHaveCount(5)
    await page.locator('.btn-next').click()
    await expect(page.locator('tbody tr')).toHaveCount(1)
    await page.getByRole('button', { name: '新增' }).click()
    const dialog = page.getByRole('dialog')
    const save = dialog.getByRole('button', { name: '保存模拟数据' })
    await save.click()
    await expect(dialog.getByText(/请填写/)).toBeVisible()
    const controls = dialog.locator('[id^="field-"]')
    for (const [i, val] of values.entries()) {
      if (val === '故障案例') {
        await dialog.locator('.el-select').click()
        await page.getByRole('option', { name: val }).click()
      } else await controls.nth(i).fill(val)
    }
    await save.click()
    await page.getByPlaceholder('搜索编号、名称或型号').fill(values[0])
    await expect(page.locator('tbody tr')).toHaveCount(1)
    await page.getByText('编辑', { exact: true }).click()
    await controls.nth(1).fill(change)
    await save.click()
    await expect(page.locator('tbody')).toContainText(change)
    await page.getByPlaceholder('搜索编号、名称或型号').fill(values[0])
    await expect(page.locator('tbody tr')).toHaveCount(1)
    await page.getByRole('button', { name: '删除', exact: true }).click()
    await page.getByRole('button', { name: '确认删除' }).click()
    await expect(page.getByText('没有符合条件的记录')).toBeVisible()
  })
}

test('看板、暗色、小屏与注销守卫', async ({ page }) => {
  await page.getByRole('button', { name: '数据看板' }).click()
  await page.getByRole('button', { name: '查看模拟图表' }).click()
  await expect(page.locator('canvas')).toHaveCount(6)
  await page.getByLabel('切换暗色').click()
  await expect(page.locator('html')).toHaveClass(/dark/)
  await page.setViewportSize({ width: 390, height: 844 })
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
  await page.getByRole('button', { name: '退出' }).click()
  await page.goto('/#/orders')
  await expect(page.getByLabel('演示访问码')).toBeVisible()
  await expect(page.getByRole('table')).toHaveCount(0)
})

test('任务事件可视化与用量缺失', async ({ page }) => {
  const id = '00000000-0000-0000-0000-000000000001'
  await page.route('**/agent/tasks', (route) =>
    route.fulfill({
      json: [
        {
          taskId: id,
          createdAt: new Date().toISOString(),
          traceId: 'demo',
          intent: 'WARRANTY',
          status: 'SUCCEEDED',
        },
      ],
    }),
  )
  await page.route('**/events?*', (route) =>
    route.fulfill({
      json: {
        items: [
          {
            sequence: 1,
            node: 'identify_intent',
            type: 'INTENT_IDENTIFIED',
            occurredAt: new Date().toISOString(),
            durationMs: 131,
            spanId: 'demo-span',
          },
        ],
        nextAfter: null,
      },
    }),
  )
  await page.getByRole('button', { name: '执行记录' }).click()
  await page.locator('.entries button').first().click()
  await expect(page.locator('.flow')).toContainText('identify_intent')
  await expect(page.locator('.span-row')).toContainText('131 ms')
  await expect(page.locator('summary')).toContainText('未上报')
})

test('目录拒绝授权时保留当前服务客户', async ({ page }) => {
  await page.route('**/admin/customers?*', route => route.fulfill({
    status: 403, json: {message:'目录权限不足'}
  }))
  await page.getByRole('button', {name:'客户管理'}).click()
  const row = page.locator('tbody tr')
  await expect(row).toHaveCount(1)
  const before = await row.innerText()
  await page.getByLabel('完整客户编号').fill('C-TEST')
  await page.getByRole('button', {name:'查询档案'}).click()
  await expect(page.getByText('目录权限不足')).toBeVisible()
  expect(await row.innerText()).toBe(before)
})
