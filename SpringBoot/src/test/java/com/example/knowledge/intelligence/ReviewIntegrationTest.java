package com.example.knowledge.intelligence;
import com.example.knowledge.entity.SysUser;
import com.example.knowledge.mapper.SysUserMapper;
import com.example.knowledge.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.http.MediaType;
import java.util.UUID;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("test")
class ReviewIntegrationTest {
 @Test void visibleCardsRespectSharingMembershipStatusAndOwnership() throws Exception {
  var u=user();var other=user();
  for(int i=0;i<5;i++) {
   String name="access-"+u.getId()+"-"+i;
   jdbc.update("INSERT INTO knowledge_base(name,owner_id,shared,status) VALUES (?,?,?,?)",name,i==0?u.getId():other.getId(),i==1,i==4?0:1);
   long kb=jdbc.queryForObject("SELECT id FROM knowledge_base WHERE name=?",Long.class,name);
   if(i==2) jdbc.update("INSERT INTO knowledge_member(knowledge_base_id,user_id,role) VALUES (?,?,'VIEWER')",kb,u.getId());
   jdbc.update("INSERT INTO review_card(user_id,study_id,knowledge_base_id,card_index,front,back,due_at) VALUES (?,?,?,0,?,'back',?)",
     u.getId(),kb,kb,"scope "+i,java.sql.Timestamp.valueOf("2020-01-01 00:00:00"));
   jdbc.update("INSERT INTO review_card(user_id,study_id,knowledge_base_id,card_index,front,back,due_at) VALUES (?,?,?,1,'foreign','back',?)",
     other.getId(),kb,kb,java.sql.Timestamp.valueOf("2020-01-01 00:00:00"));
  }
  mvc.perform(get("/api/review").header("Authorization","Bearer "+tokens.createToken(u)))
    .andExpect(status().isOk()).andExpect(jsonPath("$.data[*].front").value(org.hamcrest.Matchers.contains("scope 0","scope 1","scope 2")));
  u.setRole("ADMIN");users.updateById(u);
  mvc.perform(get("/api/review").header("Authorization","Bearer "+tokens.createToken(u)))
    .andExpect(status().isOk()).andExpect(jsonPath("$.data[*].front").value(org.hamcrest.Matchers.contains("scope 0","scope 1","scope 2","scope 3")));
 }
 @Test void inaccessibleCardsDoNotConsumeTheVisibleLimit() throws Exception {
  var u=user();var other=user();String auth="Bearer "+tokens.createToken(u);
  jdbc.update("INSERT INTO knowledge_base(name,owner_id,shared) VALUES ('private',?,false)",other.getId());
  jdbc.update("INSERT INTO knowledge_base(name,owner_id) VALUES ('visible',?)",u.getId());
  long hidden=jdbc.queryForObject("SELECT id FROM knowledge_base WHERE owner_id=?",Long.class,other.getId());
  long visible=jdbc.queryForObject("SELECT id FROM knowledge_base WHERE owner_id=?",Long.class,u.getId());
  for(int i=0;i<401;i++) jdbc.update("INSERT INTO review_card(user_id,study_id,knowledge_base_id,card_index,front,back,due_at) VALUES (?,?,?,?,?,? ,?)",
    u.getId(),visible,i<200?hidden:visible,i,"front "+i,"back",java.sql.Timestamp.valueOf("2020-01-01 00:00:00"));
  for(boolean all:new boolean[]{false,true}) mvc.perform(get("/api/review").param("all",String.valueOf(all)).header("Authorization",auth))
    .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(200))
    .andExpect(jsonPath("$.data[0].front").value("front 200"))
    .andExpect(jsonPath("$.data[199].front").value("front 399"));
 }
 @Autowired MockMvc mvc;@Autowired JdbcTemplate jdbc;@Autowired SysUserMapper users;@Autowired JwtTokenProvider tokens;@Autowired ObjectMapper json;
 private SysUser user(){var u=new SysUser();u.setUsername(UUID.randomUUID().toString());u.setPassword("unused");u.setRole("USER");u.setStatus(1);users.insert(u);return u;}
 @Test void addsOwnedStudyOnceSchedulesReviewAndRejectsForeignReview() throws Exception {
  var u=user();var other=user();String auth="Bearer "+tokens.createToken(u);
  jdbc.update("INSERT INTO knowledge_base(name,owner_id) VALUES ('review',?)",u.getId());long kb=jdbc.queryForObject("SELECT id FROM knowledge_base WHERE owner_id=?",Long.class,u.getId());
  jdbc.update("INSERT INTO study_session(user_id,knowledge_base_id,title,mode,document_ids_json,sources_json,source_notice,cards_json,questions_json) VALUES (?,?,'review','LOCAL_DEMO','[]','[]','','[{\"front\":\"问题\",\"back\":\"答案\"}]','[]')",u.getId(),kb);
  long study=jdbc.queryForObject("SELECT id FROM study_session WHERE user_id=?",Long.class,u.getId());
  mvc.perform(post("/api/study/"+study+"/review-plan").header("Authorization",auth)).andExpect(status().isOk());
  mvc.perform(post("/api/study/"+study+"/review-plan").header("Authorization",auth)).andExpect(status().isOk());
  var result=mvc.perform(get("/api/review").header("Authorization",auth)).andExpect(jsonPath("$.data.length()").value(1)).andReturn().getResponse().getContentAsString();
  long id=json.readTree(result).path("data").path(0).path("id").asLong();
  mvc.perform(post("/api/review/"+id).header("Authorization","Bearer "+tokens.createToken(other)).contentType(MediaType.APPLICATION_JSON).content("{\"rating\":\"GOOD\"}")).andExpect(status().isNotFound());
  mvc.perform(post("/api/review/"+id).header("Authorization",auth).contentType(MediaType.APPLICATION_JSON).content("{\"rating\":\"GOOD\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.intervalDays").value(1));
  mvc.perform(get("/api/review").header("Authorization",auth)).andExpect(jsonPath("$.data").isEmpty());
  mvc.perform(post("/api/review/"+id).header("Authorization",auth).contentType(MediaType.APPLICATION_JSON).content("{\"rating\":\"GOOD\"}")).andExpect(status().isConflict());
 }
 @Test void quotaIsAtomicAcrossStudiesAndAllowsRetriesAtCapacity() throws Exception {
  var u = user();
  String auth = "Bearer " + tokens.createToken(u);
  jdbc.update("INSERT INTO knowledge_base(name,owner_id) VALUES ('quota',?)", u.getId());
  long kb = jdbc.queryForObject("SELECT id FROM knowledge_base WHERE owner_id=?", Long.class, u.getId());
  String card = "{\"front\":\"question\",\"back\":\"answer\"}";
  for (var cards : java.util.List.of("["+card+","+card+"]", "["+card+"]", "["+card+"]")) {
   jdbc.update("INSERT INTO study_session(user_id,knowledge_base_id,title,mode,document_ids_json,sources_json,source_notice,cards_json,questions_json) VALUES (?,?,'quota','LOCAL_DEMO','[]','[]','',?,'[]')",
     u.getId(), kb, cards);
  }
  var studies = jdbc.queryForList("SELECT id FROM study_session WHERE user_id=? ORDER BY id", Long.class, u.getId());
  var seedCards = java.util.stream.IntStream.range(0, 4999)
    .mapToObj(index -> new Object[]{u.getId(), -1L, kb, index}).toList();
  jdbc.batchUpdate("INSERT INTO review_card(user_id,study_id,knowledge_base_id,card_index,front,back) VALUES (?,?,?,?,'front','back')", seedCards);
  mvc.perform(post("/api/study/"+studies.getFirst()+"/review-plan").header("Authorization", auth)).andExpect(status().isConflict());
  var start = new java.util.concurrent.CountDownLatch(1);
  try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
   var attempts = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
   for (var id : studies.subList(1, 3)) {
    attempts.add(executor.submit(() -> {
     start.await();
     return mvc.perform(post("/api/study/"+id+"/review-plan").header("Authorization",auth)).andReturn().getResponse().getStatus();
    }));
   }
   start.countDown();
   int first = attempts.get(0).get(10, java.util.concurrent.TimeUnit.SECONDS);
   int second = attempts.get(1).get(10, java.util.concurrent.TimeUnit.SECONDS);
   org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(200,409), java.util.stream.Stream.of(first,second).sorted().toList());
   long winner = studies.get(first == 200 ? 1 : 2);
   mvc.perform(post("/api/study/"+winner+"/review-plan").header("Authorization",auth))
     .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(0));
  }
  org.junit.jupiter.api.Assertions.assertEquals(5000, jdbc.queryForObject("SELECT COUNT(*) FROM review_card WHERE user_id=?", Integer.class, u.getId()));
 }
}
