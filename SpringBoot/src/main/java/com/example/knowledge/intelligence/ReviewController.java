package com.example.knowledge.intelligence;
import com.example.knowledge.common.*;
import com.example.knowledge.security.CurrentUser;
import com.example.knowledge.service.PermissionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.time.*;
import java.util.List;
@RestController @RequestMapping("/api")
public class ReviewController {
 private final JdbcTemplate jdbc;private final IntelligenceService study;private final PermissionService permissions;
 public ReviewController(JdbcTemplate j,IntelligenceService s,PermissionService p){jdbc=j;study=s;permissions=p;}
 public enum Rating{AGAIN,GOOD,EASY}
 public record Request(@NotNull Rating rating){}
 public record Card(long id,long studyId,long knowledgeBaseId,String front,String back,int intervalDays,int repetitions,String dueAt){}
 private final org.springframework.jdbc.core.RowMapper<Card> row=(r,i)->new Card(r.getLong("id"),r.getLong("study_id"),r.getLong("knowledge_base_id"),r.getString("front"),r.getString("back"),r.getInt("interval_days"),r.getInt("repetitions"),r.getString("due_at"));
 @Transactional @PostMapping("/study/{id}/review-plan") public Result<Integer> plan(@PathVariable Long id){
  var user = CurrentUser.require();
  // Take the user lock before the first consistent read establishes a MySQL snapshot.
  jdbc.queryForObject("SELECT id FROM sys_user WHERE id=? FOR UPDATE", Long.class, user.userId());
  var source = study.study(id, user);
  var existing = new java.util.HashSet<>(jdbc.queryForList(
    "SELECT card_index FROM review_card WHERE study_id=? AND user_id=?", Integer.class, id, user.userId()));
  var missing = java.util.stream.IntStream.range(0, source.cards().size())
    .filter(index -> !existing.contains(index)).boxed().toList();
  if (missing.isEmpty()) return Result.success(0);
  long total = jdbc.queryForObject("SELECT COUNT(*) FROM review_card WHERE user_id=?", Long.class, user.userId());
  if (total + missing.size() > 5000) throw new BusinessException(ErrorCode.CONFLICT, "复习卡片不能超过 5000 张");
  for (int index : missing) {
   var card = source.cards().get(index);
   jdbc.update("INSERT INTO review_card(user_id,study_id,knowledge_base_id,card_index,front,back) VALUES (?,?,?,?,?,?)",
     user.userId(), id, source.knowledgeBaseId(), index, card.front(), card.back());
  }
  return Result.success(missing.size());
 }
 @GetMapping("/review") public Result<List<Card>> due(@RequestParam(defaultValue="false") boolean all){
  var user=CurrentUser.require();
  // Apply access before LIMIT so revoked memberships cannot hide later accessible cards.
  var cards=jdbc.query("SELECT r.* FROM review_card r JOIN knowledge_base k ON k.id=r.knowledge_base_id WHERE r.user_id=? AND k.status=1"
    +" AND (? OR k.owner_id=? OR k.shared=true OR EXISTS (SELECT 1 FROM knowledge_member m WHERE m.knowledge_base_id=k.id AND m.user_id=?))"
    +(all?"":" AND r.due_at<=CURRENT_TIMESTAMP")+" ORDER BY r.due_at,r.id LIMIT 200",row,
    user.userId(),"ADMIN".equalsIgnoreCase(user.role()),user.userId(),user.userId());
  return Result.success(cards);
 }
 @Transactional @PostMapping("/review/{id}") public Result<Card> review(@PathVariable long id,@Valid @RequestBody Request body){
  var user=CurrentUser.require();var cards=jdbc.query("SELECT * FROM review_card WHERE id=? AND user_id=? FOR UPDATE",row,id,user.userId());
  if(cards.isEmpty())throw new BusinessException(ErrorCode.NOT_FOUND);
  var card=cards.getFirst();permissions.requireKnowledgeBaseAccess(card.knowledgeBaseId(),user,false);
  var due=jdbc.queryForObject("SELECT due_at FROM review_card WHERE id=?",java.sql.Timestamp.class,id).toLocalDateTime();
  if(due.isAfter(LocalDateTime.now()))throw new BusinessException(ErrorCode.CONFLICT,"此卡片尚未到复习时间");
  int days=body.rating()==Rating.AGAIN?0:body.rating()==Rating.EASY?Math.min(60,Math.max(3,card.intervalDays()*3)):Math.min(30,card.intervalDays()==0?1:Math.max(3,card.intervalDays()*2));
  int repetitions=body.rating()==Rating.AGAIN?0:card.repetitions()+1;
  var next=days==0?LocalDateTime.now().plusMinutes(10):LocalDateTime.now().plusDays(days);
  jdbc.update("UPDATE review_card SET interval_days=?,repetitions=?,due_at=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",days,repetitions,next,id);
  return Result.success(jdbc.queryForObject("SELECT * FROM review_card WHERE id=?",row,id));
 }
}
