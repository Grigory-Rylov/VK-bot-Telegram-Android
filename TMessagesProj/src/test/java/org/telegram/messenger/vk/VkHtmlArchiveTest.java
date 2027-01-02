package org.telegram.messenger.vk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

public class VkHtmlArchiveTest {
    @Test
    public void recognizesHtmlArchives() {
        assertTrue(VkHtmlArchive.isHtmlArchiveName("report.html.tar.gz"));
        assertTrue(VkHtmlArchive.isHtmlArchiveName("report.widgethtml.tar.gz"));
        assertFalse(VkHtmlArchive.isHtmlArchiveName("report.html"));
        assertFalse(VkHtmlArchive.isHtmlArchiveName("report.tar.gz"));
    }

    @Test
    public void stripsArchiveSuffixForFolderName() {
        assertEquals("report", VkHtmlArchive.archiveBaseName("report.html.tar.gz"));
        assertEquals("report", VkHtmlArchive.archiveBaseName("report.widgethtml.tar.gz"));
        assertEquals("report", VkHtmlArchive.archiveBaseName("report.tar.gz"));
    }

    @Test
    public void prefersIndexHtmlAsMainEntry() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("assets/style.css", new byte[0]);
        entries.put("report.html", new byte[0]);
        entries.put("index.html", new byte[0]);
        assertEquals("index.html", VkHtmlArchive.findMainHtml(entries));
    }

    @Test
    public void fallsBackToFirstHtmlEntry() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("assets/style.css", new byte[0]);
        entries.put("report.html", new byte[0]);
        assertEquals("report.html", VkHtmlArchive.findMainHtml(entries));
    }

    @Test
    public void returnsNullWhenNoHtmlEntryExists() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("assets/style.css", new byte[0]);
        assertNull(VkHtmlArchive.findMainHtml(entries));
    }
}
