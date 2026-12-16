package com.debugagent.inspector;

import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.messaging.simp.user.SimpSession;
import org.springframework.messaging.simp.user.SimpSubscription;
import org.springframework.messaging.simp.user.SimpUser;
import org.springframework.messaging.simp.user.SimpUserRegistry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * get_ws_rooms reads Spring's SimpUserRegistry the way it is shaped: subscriptions hang off a user's
 * sessions (SimpUser has no getSubscriptions) - the first version looked for it on the user and found
 * nothing, so every room count was 0 (the leader's errhost check).
 */
class WsRoomsFromSimpUserRegistryTest {

    static final class FakeRegistry implements SimpUserRegistry {
        final Map<String, SimpUser> users = new LinkedHashMap<>();

        void subscription(String userName, String destination) {
            FakeUser user = (FakeUser) users.computeIfAbsent(userName, FakeUser::new);
            FakeSession session;
            if (user.sessions.isEmpty()) {
                session = new FakeSession(user, "s-" + userName);
                user.sessions.add(session);
            } else {
                session = (FakeSession) user.sessions.iterator().next();
            }
            FakeSession owner = session;
            session.subscriptions.add(new SimpSubscription() {
                @Override public String getId() { return "sub-" + destination; }
                @Override public SimpSession getSession() { return owner; }
                @Override public String getDestination() { return destination; }
            });
        }

        @Override public SimpUser getUser(String name) { return users.get(name); }
        @Override public Set<SimpUser> getUsers() { return new LinkedHashSet<>(users.values()); }
        @Override public int getUserCount() { return users.size(); }
        @Override public java.util.Set<SimpSubscription> findSubscriptions(org.springframework.messaging.simp.user.SimpSubscriptionMatcher matcher) {
            Set<SimpSubscription> all = new LinkedHashSet<>();
            for (SimpUser u : users.values()) {
                for (SimpSession s : u.getSessions()) {
                    all.addAll(s.getSubscriptions());
                }
            }
            return all;
        }
    }

    static final class FakeUser implements SimpUser {
        final String name;
        final Set<SimpSession> sessions = new LinkedHashSet<>();
        FakeUser(String name) { this.name = name; }
        @Override public String getName() { return name; }
        @Override public java.security.Principal getPrincipal() { return null; }
        @Override public boolean hasSessions() { return !sessions.isEmpty(); }
        @Override public SimpSession getSession(String id) { return sessions.stream().filter(s -> s.getId().equals(id)).findFirst().orElse(null); }
        @Override public Set<SimpSession> getSessions() { return sessions; }
    }

    static final class FakeSession implements SimpSession {
        final SimpUser user;
        final String id;
        final Set<SimpSubscription> subscriptions = new LinkedHashSet<>();
        FakeSession(SimpUser user, String id) { this.user = user; this.id = id; }
        @Override public String getId() { return id; }
        @Override public SimpUser getUser() { return user; }
        @Override public Set<SimpSubscription> getSubscriptions() { return subscriptions; }
    }

    /** A real SimpleBrokerMessageHandler's registry: the tool reads it reflectively (package-private classes). */
    @Test
    void roomsComeFromTheSimpleBrokersOwnRegistryAnonymousOrNot() throws Exception {
        org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler handler =
                new org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler(
                        new org.springframework.messaging.support.ExecutorSubscribableChannel(),
                        new org.springframework.messaging.support.ExecutorSubscribableChannel(),
                        new org.springframework.messaging.support.ExecutorSubscribableChannel(), List.of("/topic"));
        org.springframework.messaging.simp.broker.DefaultSubscriptionRegistry registry =
                (org.springframework.messaging.simp.broker.DefaultSubscriptionRegistry) handler.getSubscriptionRegistry();
        registry.registerSubscription(subscribe("s1", "sub0", "/topic/room-a"));
        registry.registerSubscription(subscribe("s2", "sub0", "/topic/room-a"));
        registry.registerSubscription(subscribe("s2", "sub1", "/topic/room-b"));
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("simpleBroker", org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler.class, () -> handler);
            ctx.refresh();
            WebSocketInspector inspector = new WebSocketInspector();
            inspector.setApplicationContext(ctx);
            Map<String, Object> rooms = inspector.getWsRooms();
            assertEquals(2, rooms.get("total_rooms"), rooms.toString());
            @SuppressWarnings("unchecked")
            java.util.List<Map<String, Object>> list = (java.util.List<Map<String, Object>>) rooms.get("rooms");
            assertEquals("/topic/room-a", list.get(0).get("room"));
            assertEquals(2, list.get(0).get("member_count"), rooms.toString());
            assertEquals("/topic/room-b", list.get(1).get("room"));
            assertEquals(1, list.get(1).get("member_count"), rooms.toString());
            assertEquals(true, rooms.get("available"));
            assertTrue(String.valueOf(rooms.get("registry")).contains("SimpleBrokerMessageHandler subscription registry"), rooms.toString());
            registry.unregisterAllSubscriptions("s1");
            registry.unregisterAllSubscriptions("s2");
            assertEquals(0, inspector.getWsRooms().get("total_rooms"), "after both disconnect: nothing");
        }
    }

    private static org.springframework.messaging.Message<byte[]> subscribe(String sessionId, String subscriptionId, String destination) {
        org.springframework.messaging.simp.stomp.StompHeaderAccessor accessor =
                org.springframework.messaging.simp.stomp.StompHeaderAccessor.create(org.springframework.messaging.simp.stomp.StompCommand.SUBSCRIBE);
        accessor.setSessionId(sessionId);
        accessor.setSubscriptionId(subscriptionId);
        accessor.setDestination(destination);
        accessor.setLeaveMutable(true);
        return org.springframework.messaging.support.MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    @Test
    void roomsAreDestinationsAndMembersTheUsersSubscribed() throws Exception {
        FakeRegistry registry = new FakeRegistry();
        registry.subscription("alice", "/topic/room-a");
        registry.subscription("bob", "/topic/room-a");
        registry.subscription("bob", "/topic/room-b");
        registry.subscription("alice", "/topic/room-a");   // a second subscription of the same user is still one member
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("userRegistry", SimpUserRegistry.class, () -> registry);
            ctx.refresh();
            WebSocketInspector inspector = new WebSocketInspector();
            inspector.setApplicationContext(ctx);
            Map<String, Object> rooms = inspector.getWsRooms();
            assertEquals(2, rooms.get("total_rooms"), rooms.toString());
            assertEquals(2, rooms.get("users"), rooms.toString());
            @SuppressWarnings("unchecked")
            java.util.List<Map<String, Object>> list = (java.util.List<Map<String, Object>>) rooms.get("rooms");
            assertEquals("/topic/room-a", list.get(0).get("room"));
            assertEquals(2, list.get(0).get("member_count"), rooms.toString());
            assertEquals("/topic/room-b", list.get(1).get("room"));
            assertEquals(1, list.get(1).get("member_count"), rooms.toString());
            assertEquals(true, rooms.get("available"));
        }
    }
}
