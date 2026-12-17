import { expect, test } from '@playwright/test'

test('客户保修、维修确认与主管退款审批贯通', async ({ page }) => {
  const code = process.env.SERVICEPILOT_DEMO_ACCESS_CODE
  expect(code, 'Provide the local demo access code through the environment').toBeTruthy()
  await expect.poll(async () => (await page.request.get('/api/v1/agent/tasks')).status()).toBe(401)
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  await page.goto('/')
  await page.getByLabel('演示访问码').fill(code)
  await page.getByRole('button', { name: '进入工作台' }).click()
  const current = page.getByRole('region', { name: '当前咨询' })
  const begin = async (name) => {
    await page.getByRole('button', { name, exact: true }).click()
    if (name === '申请退款' && process.env.SERVICEPILOT_UI_REFUND_MESSAGE) {
      await page.getByLabel('咨询内容').fill(process.env.SERVICEPILOT_UI_REFUND_MESSAGE)
    }
    await page.getByRole('button', { name: '提交咨询' }).click()
  }

  await test.step('保修状态与时间线来自实际后端', async () => {
    await begin('查保修')
    await expect(current.getByText('保修结论')).toBeVisible()
    await expect(current.getByText('2026-12-09', { exact: true })).toBeVisible()
    await expect(current.getByText('mock-policy/w-demo14/v1 v1')).toBeVisible()
    await current.getByRole('button', { name: '查看执行记录' }).click()
    await expect(page.getByRole('heading', { name: '事件时间线' })).toBeVisible()
    await expect(page.getByText('COMPLETED', { exact: true })).toBeVisible()
    await expect(page.getByText('cite_policy', { exact: true })).toBeVisible()
    await page.getByRole('button', { name: '打开这条咨询' }).click()
  })

  await test.step('先展示维修草稿，客户确认后售后可见同一工单', async () => {
    await begin('申请维修')
    await expect(current.getByText('SP-DEMO-014-A')).toBeVisible()
    await expect(current.getByText('处理建议')).toBeVisible()
    await expect(current.getByText('mock-case/demo14-no-power', { exact: false })).toBeVisible()
    await expect(current.getByText('工单编号')).toHaveCount(0)
    await current.getByRole('button', { name: '确认创建工单' }).click()
    const receipt = current.getByText(/^REP-[0-9A-F]{28}$/)
    await expect(receipt).toBeVisible()
    const ticket = await receipt.innerText()
    await page.getByRole('navigation').getByRole('button', { name: '维修工单' }).click()
    await page.getByRole('button', { name: new RegExp(ticket) }).click()
    await expect(page.getByText('SP-DEMO-014-A')).toBeVisible()
    await expect(page.getByRole('heading', { name: '操作历史' })).toBeVisible()
    await page.getByRole('navigation').getByRole('button', { name: '客户咨询' }).click()
  })

  await test.step('整条订单项提交后由主管审批，Agent 恢复并读取结果', async () => {
    await begin('申请退款')
    await page.getByLabel('退款理由').fill('模拟申请，商品与需求不符')
    await page.getByRole('button', { name: '提交补充信息' }).click()
    await expect(current.getByText('待主管审批', { exact: true })).toBeVisible()
    const number = await current.locator('dd').first().innerText()
    await page.getByRole('navigation').getByRole('button', { name: '退款审批' }).click()
    await page.getByRole('button', { name: new RegExp(number) }).click()
    await expect(page.getByText('申请数量')).toBeVisible()
    await page.getByLabel('审批理由').fill('已核对订单项数量和模拟退款期限')
    await page.getByRole('button', { name: '提交审批决定' }).click()
    await expect(page.getByText('审批通过', { exact: true })).toBeVisible()
    await page.getByRole('navigation').getByRole('button', { name: '客户咨询' }).click()
    await expect(current.getByText('审批结果', { exact: true })).toBeVisible()
    await expect(current.getByText('已完成', { exact: true })).toBeVisible()
    await expect(current.getByText('审批通过', { exact: true })).toBeVisible()
    await current.getByRole('button', { name: '查看执行记录' }).click()
    await expect(page.getByText('WAITING_APPROVAL', { exact: true })).toBeVisible()
    const more = page.getByRole('button', { name: '加载更多事件' })
    if (await more.isVisible()) await more.click()
    await expect(page.getByText('RESUMED', { exact: true })).toHaveCount(2)
    await expect(page.getByText('COMPLETED', { exact: true })).toBeVisible()
  })
  expect(errors).toEqual([])
  await page.setViewportSize({ width: 390, height: 844 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
})
