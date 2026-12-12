package com.example.knowledge.websource;
import com.example.knowledge.entity.SysUser;
import com.example.knowledge.mapper.SysUserMapper;
import com.example.knowledge.security.JwtTokenProvider;
import com.example.knowledge.document.DocumentProcessWorker;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import java.util.UUID;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("test")
class WebSourceIntegrationTest {
 @Autowired com.example.knowledge.document.DocumentVersionActivation activation;
 @Autowired com.example.knowledge.mapper.DocumentMapper documents;
 @Autowired com.example.knowledge.service.DocumentService documentService;
 @Autowired com.example.knowledge.config.SchemaMigration migration;
 @Autowired WebSourceService sources;
 @Test void upgradeRecoversLegacyLinkToTrashedUpdate() throws Exception {
  var u=new SysUser();u.setUsername(UUID.randomUUID().toString());u.setPassword("unused");u.setRole("USER");u.setStatus(1);users.insert(u);
  var user=new com.example.knowledge.security.JwtPrincipal(u.getId(),u.getUsername(),u.getRole());
  jdbc.update("INSERT INTO knowledge_base(name,owner_id) VALUES ('legacy source',?)",u.getId());
  long kb=jdbc.queryForObject("SELECT id FROM knowledge_base WHERE owner_id=?",Long.class,u.getId());
  String url="https://example.com/legacy";
  var first=sources.save(kb,null,url,new PublicPageFetcher.Page(url,"Old","first text"),user);
  jdbc.update("UPDATE document SET status='SUCCESS' WHERE id=?",first.documentId());
  var changed=new PublicPageFetcher.Page(url,"New","second text");
  var update=sources.save(kb,first.id(),url,changed,user);
  jdbc.update("UPDATE document SET status='TRASHED',deleted_status='FAILED' WHERE id=?",update.documentId());
  jdbc.update("UPDATE web_source SET document_id=?,content_hash='legacy',title='New' WHERE id=?",update.documentId(),first.id());
  migration.afterPropertiesSet();
  org.junit.jupiter.api.Assertions.assertEquals(first.documentId(),sources.find(kb,first.id()).documentId());
  org.junit.jupiter.api.Assertions.assertEquals("WAITING",sources.save(kb,first.id(),url,changed,user).status());
 }
 @Test void failedAndTrashedUpdateLeavesPublishedSourceUsable() throws Exception {
  var u=new SysUser();u.setUsername(UUID.randomUUID().toString());u.setPassword("unused");u.setRole("USER");u.setStatus(1);users.insert(u);
  var user=new com.example.knowledge.security.JwtPrincipal(u.getId(),u.getUsername(),u.getRole());
  jdbc.update("INSERT INTO knowledge_base(name,owner_id) VALUES ('publish web version',?)",u.getId());
  long kb=jdbc.queryForObject("SELECT id FROM knowledge_base WHERE owner_id=?",Long.class,u.getId());
  String url="https://example.com/versions";
  var original=new PublicPageFetcher.Page(url,"Old","first text");
  var changed=new PublicPageFetcher.Page(url,"New","new text");
  var first=sources.save(kb,null,url,original,user);
  jdbc.update("UPDATE document SET status='SUCCESS' WHERE id=?",first.documentId());
  var failed=sources.save(kb,first.id(),url,changed,user);
  jdbc.update("UPDATE document SET status='FAILED' WHERE id=?",failed.documentId());
  documentService.delete(failed.documentId(),user);
  org.junit.jupiter.api.Assertions.assertEquals(first.documentId(),sources.find(kb,first.id()).documentId());
  org.junit.jupiter.api.Assertions.assertEquals("Old",sources.save(kb,first.id(),url,original,user).title());
  var retry=sources.save(kb,null,url,changed,user);
  org.junit.jupiter.api.Assertions.assertEquals(first.documentId(),sources.find(kb,first.id()).documentId());
  jdbc.update("UPDATE document SET status='INDEXING' WHERE id=?",retry.documentId());
  activation.activate(documents.selectById(retry.documentId()));
  var published=sources.save(kb,first.id(),url,changed,user);
  org.junit.jupiter.api.Assertions.assertEquals(retry.documentId(),published.documentId());
  org.junit.jupiter.api.Assertions.assertEquals("New",published.title());
 }
 @Test void checkingUpdatesStillWorksAfterDocumentReindex() throws Exception {
  var u=new SysUser();u.setUsername(UUID.randomUUID().toString());u.setPassword("unused");u.setRole("USER");u.setStatus(1);users.insert(u);
  jdbc.update("INSERT INTO knowledge_base(name,owner_id) VALUES ('reindexed web source',?)",u.getId());
  long kb=jdbc.queryForObject("SELECT id FROM knowledge_base WHERE owner_id=?",Long.class,u.getId());
  String auth="Bearer "+tokens.createToken(u),url="/api/knowledge-bases/"+kb+"/web-sources",remote="https://example.com/reindex";
  when(fetcher.fetch(remote)).thenReturn(new PublicPageFetcher.Page(remote,"Manual","original text"));
  var result=mvc.perform(post(url).header("Authorization",auth).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(java.util.Map.of("url",remote))))
    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
  long source=json.readTree(result).path("data").path("id").asLong(),original=json.readTree(result).path("data").path("documentId").asLong();
  jdbc.update("UPDATE document SET status='SUCCESS' WHERE id=?",original);
  var next=documentService.reindex(original,new com.example.knowledge.security.JwtPrincipal(u.getId(),u.getUsername(),u.getRole()));
  org.junit.jupiter.api.Assertions.assertEquals(original,jdbc.queryForObject("SELECT document_id FROM web_source WHERE id=?",Long.class,source));
  jdbc.update("UPDATE document SET status='INDEXING' WHERE id=?",next.id());
  activation.activate(documents.selectById(next.id()));
  mvc.perform(post(url+"/"+source+"/check").header("Authorization",auth)).andExpect(status().isOk()).andExpect(jsonPath("$.data.documentId").value(next.id()));
  // An installation upgraded after reindexing still points to the archived original.
  jdbc.update("UPDATE web_source SET document_id=? WHERE id=?", original, source);
  migration.afterPropertiesSet();
  mvc.perform(post(url+"/"+source+"/check").header("Authorization",auth)).andExpect(status().isOk())
    .andExpect(jsonPath("$.data.documentId").value(next.id()));
  when(fetcher.fetch(remote)).thenReturn(new PublicPageFetcher.Page(remote,"Manual","changed text"));
  var submitted=mvc.perform(post(url+"/"+source+"/check").header("Authorization",auth)).andExpect(status().isOk())
    .andReturn().getResponse().getContentAsString();
  long imported=json.readTree(submitted).path("data").path("documentId").asLong();
  org.junit.jupiter.api.Assertions.assertEquals(next.id(),jdbc.queryForObject("SELECT document_id FROM web_source WHERE id=?",Long.class,source));
  org.junit.jupiter.api.Assertions.assertEquals(next.id(),documents.selectById(imported).getPreviousVersionId());
 }
 @Autowired MockMvc mvc;@Autowired JdbcTemplate jdbc;@Autowired SysUserMapper users;@Autowired JwtTokenProvider tokens;@Autowired ObjectMapper json;
 @MockitoBean PublicPageFetcher fetcher;@MockitoBean DocumentProcessWorker worker;
 @Test void importsWithoutDuplicationAndChangedPageCreatesVersion() throws Exception {
  var u=new SysUser();u.setUsername(UUID.randomUUID().toString());u.setPassword("unused");u.setRole("USER");u.setStatus(1);users.insert(u);
  jdbc.update("INSERT INTO knowledge_base(name,owner_id) VALUES ('web sources',?)",u.getId());long kb=jdbc.queryForObject("SELECT id FROM knowledge_base WHERE owner_id=?",Long.class,u.getId());
  String auth="Bearer "+tokens.createToken(u),url="/api/knowledge-bases/"+kb+"/web-sources",remote="https://example.com/manual";
  when(fetcher.fetch(remote)).thenReturn(new PublicPageFetcher.Page(remote,"手册","first content"));
  var result=mvc.perform(post(url).header("Authorization",auth).contentType(MediaType.APPLICATION_JSON).content("{\"url\":\""+remote+"\"}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
  long id=json.readTree(result).path("data").path("id").asLong(),doc=json.readTree(result).path("data").path("documentId").asLong();
  jdbc.update("UPDATE document SET status='SUCCESS' WHERE id=?",doc);
  mvc.perform(post(url+"/"+id+"/check").header("Authorization",auth)).andExpect(status().isOk()).andExpect(jsonPath("$.data.documentId").value(doc));
  when(fetcher.fetch(remote)).thenReturn(new PublicPageFetcher.Page(remote,"手册","updated content"));
  mvc.perform(post(url+"/"+id+"/check").header("Authorization",auth)).andExpect(status().isOk()).andExpect(jsonPath("$.data.documentId",org.hamcrest.Matchers.not((int)doc)));
  org.junit.jupiter.api.Assertions.assertEquals("SUCCESS",jdbc.queryForObject("SELECT status FROM document WHERE id=?",String.class,doc));
  mvc.perform(get(url).header("Authorization",auth)).andExpect(jsonPath("$.data.length()").value(1));
  for (int i = 1; i <= 100; i++) {
   jdbc.update("INSERT INTO web_source(knowledge_base_id,url,url_hash,title,document_id,content_hash) VALUES (?,?,?,?,?,?)",
     kb, remote+i, "hash"+i, "page "+i, doc, "content");
  }
  var first = mvc.perform(get(url).header("Authorization",auth)).andExpect(status().isOk())
    .andExpect(jsonPath("$.data.length()").value(100)).andReturn().getResponse().getContentAsString();
  long cursor = json.readTree(first).path("data").get(99).path("id").asLong();
  mvc.perform(get(url).param("beforeId",String.valueOf(cursor)).param("limit","5").header("Authorization",auth))
    .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].id").value(id));
 }
}
