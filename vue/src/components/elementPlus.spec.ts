import { createApp } from 'vue'
import { describe, expect, it } from 'vitest'
import { installComponents } from './elementPlus'

describe('application UI plugins', () => {
  it('registers the loading directive used by chat and the source drawer', () => {
    const app = createApp({})
    app.use(installComponents)
    expect(app.directive('loading')).toBeDefined()
  })
})
