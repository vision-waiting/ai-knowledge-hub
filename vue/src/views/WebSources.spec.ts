import { mount, flushPromises } from '@vue/test-utils'
import WebSources from './WebSources.vue'
import { http } from '@/api/http'
vi.mock('@/api/http',()=>({http:{get:vi.fn().mockResolvedValue([]),post:vi.fn().mockResolvedValue({documentId:4})}}))
vi.mock('@/api/knowledge',()=>({listKnowledgeBases:vi.fn().mockResolvedValue([{id:2,name:'Team',canWrite:true}])}))
it('imports a URL and refreshes the linked sources',async()=>{
 const w=mount(WebSources,{global:{stubs:{AppLayout:{template:'<main><slot /></main>'},RouterLink:true}}});await flushPromises()
 await w.get('input[aria-label="网页地址"]').setValue('https://example.com/manual');await w.get('form').trigger('submit');await flushPromises()
 expect(http.post).toHaveBeenCalledWith('/knowledge-bases/2/web-sources',{url:'https://example.com/manual'},expect.anything())
 expect(w.text()).toContain('已提交');w.unmount()
})
it('loads older sources using the last displayed id and checks them in place',async()=>{
 const rows=Array.from({length:51},(_,i)=>({id:101-i,title:'网页 '+(101-i),documentId:101-i,status:'SUCCESS'}))
 vi.mocked(http.get).mockResolvedValueOnce(rows).mockResolvedValueOnce([rows[50]])
 const w=mount(WebSources,{global:{stubs:{AppLayout:{template:'<main><slot /></main>'},RouterLink:true}}})
 await flushPromises()
 expect(w.findAll('article')).toHaveLength(50)
 await w.get('button[type="button"]').trigger('click')
 await flushPromises()
 expect(http.get).toHaveBeenLastCalledWith('/knowledge-bases/2/web-sources',{params:{beforeId:52,limit:51}})
 expect(w.findAll('article')).toHaveLength(51)
 expect(w.find('button[type="button"]').exists()).toBe(false)
 vi.mocked(http.post).mockResolvedValueOnce(rows[50])
 await w.findAll('article')[50]!.get('button').trigger('click')
 await flushPromises()
 expect(http.post).toHaveBeenLastCalledWith('/knowledge-bases/2/web-sources/51/check',undefined,expect.anything())
 expect(w.findAll('article')).toHaveLength(51)
 w.unmount()
})
