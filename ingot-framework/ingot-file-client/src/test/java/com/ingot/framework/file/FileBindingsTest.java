package com.ingot.framework.file;

import java.net.URI;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.file.api.FileProtocol.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>来源库必须将凭证、操作、引用、水位、事件和业务修改一起提交或回滚。</p>
 * @author jy
 * @since 1.0.0
 */
class FileBindingsTest {
    private final Actor user=new Actor("TENANT","43","1","2","USER","tenant");
    private final Key key=new Key("source","member","43","1001","avatar");
    private final Clock clock=Clock.fixed(Instant.parse("2026-12-16T00:00:00Z"),ZoneOffset.UTC);
    private TransactionTemplate tx;
    private FileBindings bindings;
    private JdbcTemplate db;

    @BeforeEach void setup() {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("file-binding.sql")).execute(ds);
        var manager=new DataSourceTransactionManager(ds);
        db=new JdbcTemplate(ds);
        bindings=new FileBindings(db,manager,new ObjectMapper().findAndRegisterModules(),clock,
                Map.of("avatar",new FileBindings.BindingRule("source","member","avatar",true,null)));
        tx=new TransactionTemplate(manager);
    }
    private Registration register(String id,int seconds) {
        return new Registration(id,id,"file"+id,user.key(),"owner","43","avatar","1001",
                clock.instant().plusSeconds(seconds),"digest");
    }
    private Event bind(String op,String upload) {
        return bindings.bind(op,1,user,key,"owner","avatar","1001",upload,"1");
    }
    @Test void wrongFieldOrOwnerMustNotConsumeOrCommit() {
        bindings.register(register("x",60));
        bindings.begin("op",user.key(),"digest");
        for (var wrong:List.of(new Key("other","member","43","1001","avatar"),
                new Key("source","role","43","1001","avatar"),new Key("source","member","43","1001","photo"),
                new Key("source","member","44","1001","avatar"),key)) {
            assertThrows(RuntimeException.class,()->tx.execute(t->bindings.bind("op",1,user,wrong,
                    wrong==key?"other":"owner","avatar","1001","x","1")));
            assertEquals("READY",bindings.resolve("x","QUERY"));
            assertEquals("PENDING",bindings.operation("op",user.key()).state());
        }
        var rule=new FileBindings.BindingRule("source","member","avatar",false,null);
        assertFalse(rule.accepts(key,"other","owner",null,null));
        var create=new FileBindings.BindingRule("source","member","avatar",false,
                (from,tenant,target,to)->"new".equals(from) && to.equals("member/"+target.targetId()));
        assertTrue(create.accepts(key,"member/1001","new","43",null));
        assertFalse(create.accepts(key,"member/123","new","43",null));
    }

    @Test void clearingAbsentReferenceDoesNotCreateWatermarkOrEvent() {
        bindings.begin("empty", user.key(), FileBindings.hash("empty"));
        assertNull(tx.execute(t -> bind("empty", null)));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM fw_file_reference", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM fw_file_outbox", Integer.class));
    }

    @Test void eventRedeliveryUsesSameIdentityAndWaitsForNextScheduledAttempt() {
        bindings.register(register("a",60));
        bindings.begin("op",user.key(),FileBindings.hash("a"));
        var committed = tx.execute(t -> bind("op","a"));
        var attempts = new ArrayList<Integer>();
        for (int previous = 0; previous < 3; previous++) {
            int delivered = bindings.deliverByAttempt((event, attempt) -> {
                assertEquals(committed.eventId(), event.eventId());
                attempts.add(attempt);
                return switch (attempt) {
                    case 0 -> null;
                    case 1 -> new Receipt("other", "APPLIED", 1);
                    default -> new Receipt(event.eventId(), "DUPLICATE", 1);
                };
            });
            assertEquals(previous == 2 ? 1 : 0, delivered);
            assertEquals(0, bindings.deliver(e -> fail("同一轮不得重发")));
            db.update("UPDATE fw_file_outbox SET next_attempt=0");
        }
        assertEquals(List.of(0,1,2), attempts);
        assertEquals(0, bindings.deliver(e -> fail("已确认事件不得重发")));
    }

    @Test void eventReplicaDoesNotAcceptUnrelatedHostsOrRedirects() {
        URI primary = URI.create("https://ingot-file:5500");
        String replica = "https://ingot-file-2:5500";
        assertEquals(primary.resolve(FileClient.EVENTS), SourceFiles.eventReplica(primary, ""));
        assertEquals(URI.create(replica + FileClient.EVENTS), SourceFiles.eventReplica(primary, replica));
        for (String invalid : List.of("http://ingot-file-2:5500", "https://ingot-file-2:5545",
                "https://ingot-iam:5500", replica + "/path", replica + "?override", "https://127.0.0.1:5500")) {
            assertThrows(IllegalArgumentException.class, () -> SourceFiles.eventReplica(primary, invalid));
        }
    }

    @Test void rollbackRetainsCredentialAndTombstonesAdvanceGeneration() {
        assertEquals("READY",bindings.register(register("a",60)));
        bindings.begin("op",user.key(),FileBindings.hash("a"));
        assertThrows(IllegalStateException.class,()->bind("op","a"));
        tx.executeWithoutResult(t->{bind("op","a");t.setRollbackOnly();});
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM fw_file_reference", Integer.class));
        assertEquals("READY",bindings.resolve("a","QUERY"));
        assertEquals("PENDING",bindings.operation("op",user.key()).state());
        assertEquals(0,bindings.deliver(e->fail("不得发送已回滚事件")));
        var applied=tx.execute(t->bind("op","a"));
        assertEquals(1,applied.generation());
        assertEquals("BOUND",bindings.resolve("a","CANCEL"));
        assertThrows(RuntimeException.class,()->tx.execute(t->bind("op","a")));
        assertEquals(0,bindings.deliver(e->new Receipt(e.eventId(),"GAP",0)));
        db.update("UPDATE fw_file_outbox SET next_attempt=0");
        assertEquals(1,bindings.deliver(e->new Receipt(e.eventId(),"DUPLICATE",1)));
        bindings.begin("clear",user.key(),FileBindings.hash("clear"));
        var clear=tx.execute(t->bind("clear",null));
        assertEquals(applied.current().refId(),clear.previousRefId());
        assertEquals(1,bindings.deliver(e->new Receipt(e.eventId(),"APPLIED",2)));
        assertEquals(2L,db.queryForObject("SELECT confirmed_generation FROM fw_file_reference",Long.class));
        bindings.register(register("b",60));
        bindings.begin("replace",user.key(),FileBindings.hash("b"));
        assertEquals(3,tx.execute(t->bind("replace","b")).generation());
    }
    @Test void lateRegistrationAndFencedOperationCannotReopen() {
        assertEquals("UNKNOWN",bindings.resolve("a","QUERY"));
        assertEquals("CANCELLED",bindings.resolve("a","CANCEL"));
        assertEquals("CANCELLED",bindings.register(register("a",30)));
        assertEquals("EXPIRED",bindings.register(register("b",0)));
        assertEquals("EXPIRED",bindings.register(register("b",10)));
        assertTrue(bindings.begin("op",user.key(),FileBindings.hash("b")));
        assertFalse(bindings.begin("op",user.key(),FileBindings.hash("b")));
        assertTrue(bindings.begin("op","other",FileBindings.hash("b")));
        assertThrows(IllegalStateException.class,()->bindings.begin("op",user.key(),FileBindings.hash("c")));
        assertFalse(bindings.fail("op",user.key(),2,true));
        assertFalse(bindings.fail("op",user.key(),1,false));
        assertTrue(bindings.fail("op",user.key(),1,true));
        assertThrows(IllegalStateException.class,()->tx.execute(t->bind("op","a")));
    }
    @Test void concurrentInitialBindingsForDifferentMembersCommitIndependently() throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            List<Future<Event>> results = new ArrayList<>();
            for (String member : List.of("1001", "1002")) {
                var target = new Key("source", "member", "43", member, "avatar");
                bindings.register(new Registration(member, member, "file" + member, user.key(),
                        "owner", "43", "avatar", member, clock.instant().plusSeconds(60), "digest"));
                bindings.begin(member, user.key(), FileBindings.hash(member));
                results.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return tx.execute(t -> bindings.bind(member, 1, user, target, "owner",
                            "avatar", member, member, "1"));
                }));
            }
            for (var result : results) {
                var event = result.get(5, TimeUnit.SECONDS);
                assertEquals(1, event.generation());
                assertNull(event.previousRefId());
            }
        }
        assertEquals(2, db.queryForObject("SELECT COUNT(DISTINCT ref_id) FROM fw_file_reference", Integer.class));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM fw_file_outbox", Integer.class));
    }

    @Test void concurrentConsumptionHasOneWinner() throws Exception {
        bindings.register(register("a",60));
        var start=new CountDownLatch(1);
        try (var pool=Executors.newFixedThreadPool(2)) {
            List<Future<Boolean>> results=new ArrayList<>();
            for (String id:List.of("one","two")) {
                bindings.begin(id,user.key(),FileBindings.hash(id));
                results.add(pool.submit(()->{
                    start.await();
                    try { tx.execute(t->bind(id,"a")); return true; }
                    catch (RuntimeException rejected) { return false; }
                }));
            }
            start.countDown();
            assertNotEquals(results.getFirst().get(5,TimeUnit.SECONDS),results.getLast().get(5,TimeUnit.SECONDS));
            assertEquals("BOUND",bindings.resolve("a","QUERY"));
        }
    }
    @Test void signedRequestBindsAudienceBodyIdentityTimeAndNonce() {
        var secret=new byte[32];
        var sender=new FileClient("source","file",secret,clock);
        var body=new byte[]{1};
        var proof=sender.sign(FileClient.EVENTS,body,user.key());
        Set<String> used=new HashSet<>();
        assertFalse(sender.verify(proof,FileClient.EVENTS,new byte[]{2},user.key(),(k,t)->true));
        assertFalse(sender.verify(proof,FileClient.EVENTS,body,"other",(k,t)->true));
        assertFalse(new FileClient("source","iam",secret,clock).verify(proof,FileClient.EVENTS,body,user.key(),(k,t)->true));
        assertFalse(new FileClient("source","file",secret,Clock.offset(clock,Duration.ofSeconds(31)))
                .verify(proof,FileClient.EVENTS,body,user.key(),(k,t)->true));
        assertTrue(sender.verify(proof,FileClient.EVENTS,body,user.key(),(k,t)->used.add(k)));
        assertFalse(sender.verify(proof,FileClient.EVENTS,body,user.key(),(k,t)->used.add(k)));
    }
}
