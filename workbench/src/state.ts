import { defineStore } from 'pinia'
import { lock, unlock } from './api.js'

export type Row = Record<string, string>
export const useSession = defineStore('session', {
  state: () => ({
    signedIn: false,
    currentTask: '',
    messages: {} as Record<string, string[]>,
    samples: {} as Record<string, Row[]>,
    dark: localStorage.getItem('sp-theme') === 'dark',
    inputRate: 0,
    outputRate: 0,
  }),
  actions: {
    async login(code: string) {
      await unlock(code.trim())
      this.signedIn = true
    },
    logout() {
      lock()
      this.$reset()
    },
  },
})
