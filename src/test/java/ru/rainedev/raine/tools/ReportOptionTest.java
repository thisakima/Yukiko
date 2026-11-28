package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.*;

import it.tdlight.jni.TdApi;
import org.junit.jupiter.api.Test;

class ReportOptionTest {
    @Test
    void neverChoosesUnrelatedReportReason() {
        var spam = new TdApi.ReportOption(new byte[]{1}, "Spam");
        var violence = new TdApi.ReportOption(new byte[]{2}, "Violence");
        var options = new TdApi.ReportOption[]{spam, violence};
        assertSame(violence, TelegramTools.pickReportOption(options, "violence"));
        assertNull(TelegramTools.pickReportOption(options, "copyright"));
        assertNull(TelegramTools.pickReportOption(null, "spam"));
    }
}
