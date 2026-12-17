const labels = {
  QUEUED: '排队中', RUNNING: '处理中', WAITING_CUSTOMER: '待客户操作', WAITING_APPROVAL: '待主管审批',
  SUCCEEDED: '已完成', FAILED: '失败', NEEDS_REVIEW: '待人工复核',
  OPEN: '待受理', IN_PROGRESS: '处理中', RESOLVED: '已解决', CLOSED: '已关闭', ARCHIVED: '已归档',
  PENDING_APPROVAL: '待审批', APPROVED: '审批通过', REJECTED: '审批拒绝',
  IN_WARRANTY: '保修期内', OUT_OF_WARRANTY: '已过保', UNDETERMINED: '暂无法判定',
  WARRANTY: '保修咨询', REPAIR: '维修申请', REFUND: '退款申请', UNKNOWN: '意图未确定',
  EVIDENCE_INSUFFICIENT: '可核对的知识库依据不足', POLICY_CONFLICT: '知识库依据与业务规则冲突',
  REVIEW_REQUIRED: '需要人工复核',
}

export const label = (value) => labels[value] || value || '—'
export const time = (value) => value ? new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium',
}).format(new Date(value)) : '—'
