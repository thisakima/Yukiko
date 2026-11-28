package ru.rainedev.raine.telegram;

import it.tdlight.jni.TdApi;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Круг общения: открытый режим и режим «только контакты». */
class LockdownTest {

    private static final long ACCOUNT = 1864770113L;
    private static final long STRANGER = 555L;

    private static TdApi.Chat privateChat(long userId) {
        TdApi.Chat chat = new TdApi.Chat();
        chat.id = userId;
        chat.type = new TdApi.ChatTypePrivate(userId);
        return chat;
    }

    private static TdApi.Chat channel() {
        TdApi.Chat chat = new TdApi.Chat();
        chat.id = -100L;
        TdApi.ChatTypeSupergroup type = new TdApi.ChatTypeSupergroup();
        type.isChannel = true;
        chat.type = type;
        return chat;
    }

    @Test
    void contactsOnlyLetsAcquaintancesIn() {
        Lockdown lockdown = new Lockdown(Lockdown.Mode.CONTACTS_ONLY, ACCOUNT);

        assertTrue(lockdown.allows(privateChat(ACCOUNT), false));
        assertTrue(lockdown.allows(privateChat(STRANGER), true));
        assertFalse(lockdown.allows(privateChat(STRANGER), false));
    }

    @Test
    void channelsAreReadableEvenInStrictMode() {
        // канал — лента новостей: ответить туда нельзя, и написать ей оттуда тоже
        assertTrue(new Lockdown(Lockdown.Mode.CONTACTS_ONLY, ACCOUNT).allows(channel(), false));
    }

    @Test
    void groupChatsAreAllowedAmongContacts() {
        // в группу её позвали, и переписка там общая, а не личная
        TdApi.Chat group = new TdApi.Chat();
        group.id = -200L;
        group.type = new TdApi.ChatTypeBasicGroup();

        assertTrue(new Lockdown(Lockdown.Mode.CONTACTS_ONLY, ACCOUNT).allows(group, false));
    }

    @Test
    void openModeAllowsEveryone() {
        Lockdown lockdown = new Lockdown(Lockdown.Mode.NONE, ACCOUNT);

        assertTrue(lockdown.allows(privateChat(STRANGER), false));
        assertTrue(lockdown.allowsSender(STRANGER, false));
    }

    @Test
    void incomingMessagesFollowTheSameRule() {
        Lockdown strict = new Lockdown(Lockdown.Mode.CONTACTS_ONLY, ACCOUNT);

        // сама себе — всегда; знакомый проходит; незнакомец без контакта — нет
        assertTrue(strict.allowsSender(ACCOUNT, false));
        assertTrue(strict.allowsSender(STRANGER, true));
        assertFalse(strict.allowsSender(STRANGER, false));
    }

    @Test
    void unknownSettingFallsBackToStrictest() {
        // опечатка в настройке не должна молча открывать её всему миру
        assertEquals(Lockdown.Mode.CONTACTS_ONLY, Lockdown.Mode.of("абракадабра"));
        assertEquals(Lockdown.Mode.CONTACTS_ONLY, Lockdown.Mode.of(null));
        assertEquals(Lockdown.Mode.NONE, Lockdown.Mode.of("none"));
        assertEquals(Lockdown.Mode.CONTACTS_ONLY, Lockdown.Mode.of("contacts_only"));
    }
}
