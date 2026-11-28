package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.microsoft.playwright.Route;
import it.tdlight.jni.TdApi;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.browser.Browser;
import ru.rainedev.raine.browser.BrowserTools;
import ru.rainedev.raine.browser.HumanInput;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.LifeLoop;
import ru.rainedev.raine.core.Notification;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;
import ru.rainedev.raine.phone.ChatScreen;
import ru.rainedev.raine.phone.MessageFormatter;
import ru.rainedev.raine.tools.TelegramTools;

class ChatReadReceiptsTest {
    private static final long CHAT_ID = 42;
    private static final long SELF_ID = 7;
    private static final long FIRST = 1L << 20;
    private static final long SECOND = 2L << 20;
    private static final long LATEST = 3L << 20;

    @Test
    void openingChatReadsThroughTheNewestIncomingMessageEvenWhenHistoryIsMissingIt() {
        var tdlib = new FakeTdlib(message(LATEST, false, "newest"),
                message(SECOND, false, "second"), message(FIRST, false, "first"));
        var tools = tdlib.tools(false);

        String result = tools.openById().handler().call(
                JsonNodeFactory.instance.objectNode().put("chat_id", CHAT_ID), ignored -> {});

        assertTrue(result.contains("newest"), result);
        assertFalse(result.contains(" unread"), result);
        assertEquals(LATEST, tdlib.readThrough);
        assertArrayEquals(new long[]{FIRST, SECOND, LATEST}, tdlib.receipts().getFirst().messageIds);
        int open = tdlib.first(TdApi.OpenChat.class);
        int history = tdlib.first(TdApi.GetChatHistory.class);
        int view = tdlib.first(TdApi.ViewMessages.class);
        assertTrue(open < history && history < view);
    }

    @Test
    void openingChatWithOnlyOutgoingMessagesInThePageStillMovesTheReadCursor() {
        TdApi.Message pending = message(LATEST + 1, true, "pending");
        pending.sendingState = new TdApi.MessageSendingStatePending();
        var tdlib = new FakeTdlib(pending, pending, message(LATEST, true, "sent"));
        tdlib.readThrough = FIRST;

        tdlib.tools(false).open(CHAT_ID).handler().call(JsonNodeFactory.instance.objectNode(), ignored -> {});

        assertEquals(LATEST, tdlib.readThrough);
        assertArrayEquals(new long[]{LATEST}, tdlib.receipts().getFirst().messageIds);
    }

    @Test
    void explicitReadToolsUseTheChatHeadEvenIfHistoryIsEmpty() {
        var tdlib = new FakeTdlib(message(LATEST, false, "newest"));
        var tools = tdlib.tools(false);
        var args = JsonNodeFactory.instance.objectNode().put("chat_id", CHAT_ID);
        assertTrue(tools.leaveOnReadTool().handler().call(args, ignored -> {}).startsWith("Read it"));
        assertEquals("Chat marked as read.", tools.markChatRead(CHAT_ID).handler().call(args, ignored -> {}));
        assertEquals(LATEST, tdlib.readThrough);
        assertEquals(2, tdlib.receipts().size());
    }

    @Test
    void repeatedOpeningBalancesTdlibOpenCountEvenAfterDisconnect() {
        var tdlib = new FakeTdlib(message(FIRST, false, "first"));
        var tools = tdlib.tools(false);
        var args = JsonNodeFactory.instance.objectNode();
        tools.open(CHAT_ID).handler().call(args, ignored -> {});
        tools.open(CHAT_ID).handler().call(args, ignored -> {});
        tdlib.delivery.connection(false);
        tools.closeOpened();

        assertEquals(0, tdlib.opens);
        assertEquals(1, tdlib.requests.stream().filter(TdApi.OpenChat.class::isInstance).count());
        assertEquals(1, tdlib.requests.stream().filter(TdApi.CloseChat.class::isInstance).count());
    }

    @Test
    void readOnlyShowsTheHistoryWithoutReadReceipts() {
        var tdlib = new FakeTdlib(message(FIRST, false, "first"));
        String result = tdlib.tools(true).open(CHAT_ID).handler().call(
                JsonNodeFactory.instance.objectNode(), ignored -> {});

        assertTrue(result.contains("first"), result);
        assertTrue(result.contains(" unread"), result);
        assertEquals(0, tdlib.opens);
        assertTrue(tdlib.receipts().isEmpty());
    }

    @Test
    void ackWithoutAnInboxUpdateStillShowsTheChatAndDoesNotClaimItWasRead() {
        var tdlib = new FakeTdlib(message(FIRST, false, "first"));
        tdlib.updateInbox = false;
        var tools = tdlib.tools(false);
        var args = JsonNodeFactory.instance.objectNode().put("chat_id", CHAT_ID);

        String result = tools.openById().handler().call(args, ignored -> {});
        assertTrue(result.contains("first"), result);
        assertTrue(result.contains("has not yet updated"), result);
        assertTrue(tools.leaveOnReadTool().handler().call(args, ignored -> {}).contains("has not yet updated"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RAINE_TEST_BROWSER", matches = "1")
    void opensTelegramAndBrowsesOnItsOwnThenResumesAfterAPause(@TempDir Path dir) throws Exception {
        var tdlib = new FakeTdlib(message(FIRST, false, "Weekend plans"));
        var telegramTools = tdlib.tools(false);
        var config = new Config.Browser(true, true, "firefox", "firefox", dir, "ru-RU",
                "Europe/Moscow", 1280, 800, "", "", 0);
        CountDownLatch resumed = new CountDownLatch(1);
        AtomicInteger steps = new AtomicInteger();
        String url = "https://browser-test.invalid/weekend";
        var model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }

            @Override public ChatResponse chat(String system, List<Message> history, JsonNode schema) {
                int step = steps.incrementAndGet();
                List<String> context = history.stream().map(Message::content).filter(java.util.Objects::nonNull).toList();
                return switch (step) {
                    case 1 -> {
                        assertTrue(schema.toString().contains("browser_open"));
                        assertTrue(schema.toString().contains("open_chat_by_id"));
                        assertTrue(context.stream().noneMatch(s -> s.contains("<incoming_notifications>")));
                        yield act(step, "open_chat_by_id", "{\"chat_id\":42}");
                    }
                    case 2 -> {
                        assertTrue(context.stream().anyMatch(s -> s.contains("Weekend plans")), context.toString());
                        yield act(step, "browser_open", "{\"url\":\"" + url + "\"}");
                    }
                    case 3 -> {
                        assertTrue(context.stream().anyMatch(s -> s.contains("New Telegram message")), context.toString());
                        assertTrue(context.stream().anyMatch(s -> s.contains("Weekend guide")), context.toString());
                        yield act(step, "browser_tabs", "{}");
                    }
                    case 4 -> {
                        assertTrue(context.getLast().contains(url), context.toString());
                        yield act(step, "pause", "{\"minutes\":0}");
                    }
                    case 5 -> {
                        String recent = context.stream().filter(s -> s.startsWith("Recent activity")).findFirst().orElseThrow();
                        assertTrue(recent.contains("chat_id=42"), recent);
                        assertTrue(recent.contains(url), recent);
                        yield act(step, "browser_screenshot", "{}");
                    }
                    default -> {
                        assertTrue(context.getLast().contains("Weekend guide"), context.toString());
                        resumed.countDown();
                        yield act(step, "wait", "{\"minutes\":60}");
                    }
                };
            }

            private ChatResponse act(int step, String name, String arguments) {
                var call = new ToolCall("step_" + step, "function", new ToolCall.Function(name, arguments));
                var message = new Message(Message.Role.ASSISTANT, null, List.of(call), null, null);
                return new ChatResponse("test", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
            }
        };
        try (var browser = new Browser(config)) {
            var browserTools = new BrowserTools(browser, new HumanInput(new Random(1)), null, dir.resolve("b"), dir);
            var loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null, null, () -> {
                var tools = new Toolbox(telegramTools.openById());
                browserTools.tools().forEach(tools::add);
                return tools;
            });
            loop.onMomentEnded(telegramTools::closeOpened);
            browser.onContext(context -> {
                context.route(url, route -> {
                    loop.submit(new Notification("New Telegram message (chat_id=42)"));
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                            .setBody("<title>Weekend guide</title><p>Upcoming exhibitions</p>"));
                });
                return null;
            });
            try {
                loop.start();
                assertTrue(resumed.await(12, TimeUnit.SECONDS), "The moment did not resume the open browser page. Step " + steps.get());
                assertEquals(FIRST, tdlib.readThrough);
                assertEquals(0, tdlib.opens);
            } finally {
                loop.stop();
                assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
            }
        }
    }

    private static TdApi.Message message(long id, boolean outgoing, String text) {
        var message = new TdApi.Message();
        message.id = id;
        message.chatId = CHAT_ID;
        message.isOutgoing = outgoing;
        message.senderId = new TdApi.MessageSenderUser(outgoing ? SELF_ID : CHAT_ID);
        var content = new TdApi.MessageText();
        content.text = new TdApi.FormattedText(text, new TdApi.TextEntity[0]);
        message.content = content;
        return message;
    }

    private static final class FakeTdlib implements Telegram.Requests {
        final TelegramDelivery delivery = new TelegramDelivery(null, Clock.systemUTC(), Duration.ofSeconds(1), Duration.ZERO);
        final List<TdApi.Function<?>> requests = new ArrayList<>();
        final TdApi.Message head;
        final TdApi.Message[] page;
        int opens;
        long readThrough;
        boolean updateInbox = true;

        FakeTdlib(TdApi.Message head, TdApi.Message... page) {
            this.head = head;
            this.page = page;
            delivery.connection(true);
        }

        TelegramTools tools(boolean readOnly) {
            var me = new TdApi.User();
            me.id = SELF_ID;
            var telegram = new Telegram(this, CompletableFuture.completedFuture(me), "Yukiko", delivery);
            telegram.readOnly(readOnly);
            TelegramActions actions = readOnly ? new TelegramActions.ReadOnly() : new TelegramActions.Live(telegram);
            var screen = new ChatScreen(new MessageFormatter(id -> "user " + id, MessageFormatter.ReplyLookup.NONE));
            return new TelegramTools(telegram, actions, screen, null, null);
        }

        List<TdApi.ViewMessages> receipts() {
            return requests.stream().filter(TdApi.ViewMessages.class::isInstance)
                    .map(TdApi.ViewMessages.class::cast).toList();
        }

        int first(Class<?> type) {
            return requests.indexOf(requests.stream().filter(type::isInstance).findFirst().orElseThrow());
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T extends TdApi.Object> CompletableFuture<T> send(TdApi.Function<T> request) {
            requests.add(request);
            TdApi.Object response = switch (request) {
                case TdApi.GetChat get -> {
                    assertEquals(CHAT_ID, get.chatId);
                    var chat = new TdApi.Chat();
                    chat.id = CHAT_ID;
                    chat.title = "Personal chat";
                    chat.type = new TdApi.ChatTypePrivate(CHAT_ID);
                    chat.lastMessage = head;
                    chat.lastReadInboxMessageId = readThrough;
                    yield chat;
                }
                case TdApi.GetChatHistory history -> {
                    assertEquals(CHAT_ID, history.chatId);
                    yield new TdApi.Messages(page.length, history.fromMessageId == 0 ? page : new TdApi.Message[0]);
                }
                case TdApi.OpenChat ignored -> {
                    opens++;
                    yield new TdApi.Ok();
                }
                case TdApi.CloseChat ignored -> {
                    opens--;
                    yield new TdApi.Ok();
                }
                case TdApi.ViewMessages view -> {
                    assertEquals(CHAT_ID, view.chatId);
                    assertTrue(view.forceRead);
                    assertInstanceOf(TdApi.MessageSourceChatHistory.class, view.source);
                    if (updateInbox) {
                        readThrough = Math.max(readThrough, Arrays.stream(view.messageIds).max().orElseThrow());
                    }
                    yield new TdApi.Ok();
                }
                case TdApi.SetOption ignored -> new TdApi.Ok();
                case TdApi.SendChatAction ignored -> new TdApi.Ok();
                case TdApi.GetUser ignored -> new TdApi.User();
                default -> throw new AssertionError("Unexpected TDLib request: " + request.getClass().getSimpleName());
            };
            return CompletableFuture.completedFuture((T) response);
        }
    }
}
