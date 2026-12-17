import { createRouter, createWebHashHistory } from 'vue-router'
import { useSession } from './state'

export const resources = {
  products: '商品管理',
  orders: '订单管理',
  customers: '客户管理',
  warranty: '保修规则',
  policies: '退款政策',
  knowledge: '知识库管理',
}
export type Resource = keyof typeof resources
export const navigation = [
  ['dashboard', '数据看板', 'DataAnalysis'],
  ['consult', '客户咨询', 'ChatDotRound'],
  ['repairs', '维修工单', 'Tools'],
  ['refunds', '退款审批', 'Stamp'],
  ['events', '执行记录', 'Connection'],
  ...Object.entries(resources).map(([key, title], i) => [
    key,
    title,
    ['Box', 'Tickets', 'User', 'Medal', 'DocumentChecked', 'Reading'][i],
  ]),
]
export const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/', redirect: '/consult' },
    { path: '/login', component: { render: () => null } },
    { path: '/consult', component: () => import('./Consultation.vue') },
    { path: '/dashboard', component: () => import('./Dashboard.vue') },
    ...['repairs', 'refunds'].map((mode) => ({
      path: '/' + mode,
      component: () => import('./Operations.vue'),
      props: { mode },
    })),
    {
      path: '/events/:id?',
      component: () => import('./Timeline.vue'),
      props: (r) => ({ selectedTask: r.params.id || '' }),
    },
    ...Object.keys(resources).map((resource) => ({
      path: '/' + resource,
      component: () => import('./Management.vue'),
      props: { resource },
    })),
    { path: '/:pathMatch(.*)*', redirect: '/consult' },
  ],
  scrollBehavior: () => ({ top: 0 }),
})
router.beforeEach((to) => {
  if (!useSession().signedIn && to.path != '/login') return { path: '/login', query: { next: to.fullPath } }
  if (useSession().signedIn && to.path === '/login') return '/consult'
})
