/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.wui.api.v2.utils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.roda.core.data.common.RodaConstants;
import org.roda.core.storage.RangeConsumesOutputStream;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * Förhandsgranskning av HTML visas i en iframe som inte skickar Range. Svaret
 * måste då vara inline (annars laddas filen ned) och sandlådat (annars kör
 * arkiverad HTML skript i ETERNAs origin).
 */
@Test(groups = {RodaConstants.TEST_GROUP_ALL})
public class ApiUtilsRangeResponseTest {

  private Path file;

  @BeforeMethod
  public void createFile() throws IOException {
    file = Files.createTempFile("preview", ".html");
    Files.writeString(file, "<html><body>hej</body></html>", StandardCharsets.UTF_8);
  }

  @AfterMethod
  public void deleteFile() throws IOException {
    Files.deleteIfExists(file);
  }

  private ResponseEntity<StreamingResponseBody> respond(boolean inline) {
    return ApiUtils.rangeResponse(new HttpHeaders(), new RangeConsumesOutputStream(file, "text/html"), inline);
  }

  public void withoutRangeAndInlineServesInlineInSandbox() {
    HttpHeaders headers = respond(true).getHeaders();

    Assert.assertTrue(headers.getFirst(HttpHeaders.CONTENT_DISPOSITION).startsWith("inline;"));
    Assert.assertEquals(headers.getFirst("Content-Security-Policy"), "sandbox");
  }

  public void withoutRangeDefaultsToAttachment() {
    HttpHeaders headers = respond(false).getHeaders();

    Assert.assertTrue(headers.getFirst(HttpHeaders.CONTENT_DISPOSITION).startsWith("attachment;"));
    Assert.assertNull(headers.getFirst("Content-Security-Policy"));
  }
}
