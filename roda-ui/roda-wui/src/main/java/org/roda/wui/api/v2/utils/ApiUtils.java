/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.wui.api.v2.utils;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.util.Date;

import org.roda.core.RodaCoreFactory;
import org.roda.core.data.exceptions.AuthorizationDeniedException;
import org.roda.core.data.exceptions.GenericException;
import org.roda.core.data.exceptions.NotFoundException;
import org.roda.core.data.exceptions.RequestNotValidException;
import org.roda.core.data.v2.ConsumesOutputStream;
import org.roda.core.data.v2.IsRODAObject;
import org.roda.core.data.v2.LiteRODAObject;
import org.roda.core.data.v2.StreamResponse;
import org.roda.core.data.v2.common.Pair;
import org.roda.core.model.ModelService;
import org.roda.core.storage.BinaryConsumesOutputStream;
import org.roda.core.storage.RangeConsumesOutputStream;
import org.roda.wui.common.model.RequestContext;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.util.UriUtils;

public class ApiUtils {

  public static ResponseEntity<StreamingResponseBody> okResponse(StreamResponse streamResponse) {
    return okResponse(streamResponse, null);
  }

  public static ResponseEntity<StreamingResponseBody> okResponse(StreamResponse streamResponse, WebRequest request) {
    if (request != null && request.checkNotModified(streamResponse.getLastModified().getTime())) {
      return ResponseEntity.status(304).build();
    }

    HttpHeaders responseHeaders = new HttpHeaders();
    StreamingResponseBody responseStream = outputStream -> streamResponse.getStream().consumeOutputStream(outputStream);

    responseHeaders.add("Content-Type", streamResponse.getStream().getMediaType());
    responseHeaders.add(HttpHeaders.CONTENT_DISPOSITION,
      "attachment; filename=\"" + streamResponse.getStream().getFileName() + "\"");
    responseHeaders.add("Content-Length", String.valueOf(streamResponse.getStream().getSize()));

    Date lastModifiedDate = streamResponse.getStream().getLastModified();

    if (lastModifiedDate != null) {
      CacheControl cacheControl = CacheControl.noCache().cachePrivate().noTransform();
      String eTag = lastModifiedDate.toInstant().toString();
      return ResponseEntity.ok().headers(responseHeaders).cacheControl(cacheControl).eTag(eTag).body(responseStream);
    }

    return ResponseEntity.ok().headers(responseHeaders).body(responseStream);
  }

  /**
   * Like {@link #okResponse(StreamResponse)}, but with the file name encoded
   * per RFC 6266 so that non-ASCII characters survive, and without a
   * {@code Content-Length} when the length is not known up front (as is the
   * case while streaming a zip).
   * <p>
   * The plain {@code okResponse} interpolates the file name raw; fixing that
   * for every download in the system is a separate job.
   */
  public static ResponseEntity<StreamingResponseBody> okResponseWithEncodedFileName(StreamResponse streamResponse) {
    ConsumesOutputStream stream = streamResponse.getStream();
    HttpHeaders responseHeaders = new HttpHeaders();
    StreamingResponseBody responseStream = stream::consumeOutputStream;

    responseHeaders.add(HttpHeaders.CONTENT_TYPE, stream.getMediaType());
    responseHeaders.add(HttpHeaders.CONTENT_DISPOSITION, contentDispositionAttachment(stream.getFileName()));
    if (stream.getSize() >= 0) {
      responseHeaders.add(HttpHeaders.CONTENT_LENGTH, String.valueOf(stream.getSize()));
    }

    return ResponseEntity.ok().headers(responseHeaders).body(responseStream);
  }

  /**
   * Builds an RFC 6266 {@code Content-Disposition}: an ASCII fallback for
   * clients that only understand {@code filename}, plus the UTF-8 form that
   * carries the real name.
   */
  static String contentDispositionAttachment(String fileName) {
    String asciiFallback = Normalizer.normalize(fileName, Normalizer.Form.NFD)
      .replaceAll("\\p{InCombiningDiacriticalMarks}+", "").replaceAll("[^\\x20-\\x7E]", "_").replace("\"", "_")
      .replace("\\", "_");

    return "attachment; filename=\"" + asciiFallback + "\"; filename*=UTF-8''"
      + UriUtils.encode(fileName, StandardCharsets.UTF_8);
  }

  /**
   * @param inline
   *          serve a request without {@code Range} inline instead of as an
   *          attachment, so that a browser frame (e.g. the HTML preview) can
   *          show it. The response is then sandboxed, so archived content
   *          cannot run scripts in this origin.
   */
  public static ResponseEntity<StreamingResponseBody> rangeResponse(HttpHeaders headers,
    RangeConsumesOutputStream consumesOutputStream, boolean inline) {
    final HttpHeaders responseHeaders = new HttpHeaders();
    StreamingResponseBody responseStream;

    if (headers.getRange().isEmpty()) {
      responseStream = consumesOutputStream::consumeOutputStream;
      responseHeaders.add("Content-Type", consumesOutputStream.getMediaType());
      responseHeaders.add(HttpHeaders.CONTENT_DISPOSITION,
        (inline ? "inline" : "attachment") + "; filename=\"" + consumesOutputStream.getFileName() + "\"");
      if (inline) {
        responseHeaders.add("Content-Security-Policy", "sandbox");
      }
      responseHeaders.add("Content-Length", String.valueOf(consumesOutputStream.getSize()));

      return ResponseEntity.ok().headers(responseHeaders).body(responseStream);
    }

    HttpRange range = headers.getRange().getFirst();
    long start = range.getRangeStart(consumesOutputStream.getSize());
    long end = range.getRangeEnd(consumesOutputStream.getSize());

    String contentLength = String.valueOf((end - start) + 1);
    responseHeaders.add(HttpHeaders.CONTENT_TYPE, consumesOutputStream.getMediaType());
    responseHeaders.add(HttpHeaders.CONTENT_LENGTH, contentLength);
    responseHeaders.add(HttpHeaders.CONTENT_DISPOSITION,
      "inline; filename=\"" + consumesOutputStream.getFileName() + "\"");
    responseHeaders.add(HttpHeaders.ACCEPT_RANGES, "bytes");
    responseHeaders.add(HttpHeaders.CONTENT_RANGE,
      "bytes" + " " + start + "-" + end + "/" + consumesOutputStream.getSize());

    responseStream = os -> (consumesOutputStream).consumeOutputStream(os, start, end);

    Date lastModifiedDate = consumesOutputStream.getLastModified();
    if (lastModifiedDate != null) {
      CacheControl cacheControl = CacheControl.empty().cachePrivate().sMaxAge(Duration.ofSeconds(60));
      responseHeaders.add(HttpHeaders.CACHE_CONTROL, cacheControl.getHeaderValue());
      responseHeaders.setETag(Long.toString(lastModifiedDate.getTime()));
      responseHeaders.add(HttpHeaders.LAST_MODIFIED, consumesOutputStream.getLastModified().toString());
    }

    return new ResponseEntity<>(responseStream, responseHeaders, HttpStatus.PARTIAL_CONTENT);
  }

  public static StreamResponse download(RequestContext requestContext, IsRODAObject object, String... pathPartials)
      throws GenericException, RequestNotValidException, NotFoundException, AuthorizationDeniedException {
    return download(requestContext, object, null, false, pathPartials);
  }

  public static StreamResponse download(RequestContext requestContext, LiteRODAObject lite, String... pathPartials)
          throws GenericException, RequestNotValidException, NotFoundException, AuthorizationDeniedException {
    return download(requestContext,lite, null, false, pathPartials);
  }

  public static StreamResponse download(RequestContext requestContext, IsRODAObject object, String fileName, boolean addTopDirectory,
    String... pathPartials)
      throws GenericException, RequestNotValidException, NotFoundException, AuthorizationDeniedException {
    ModelService model = requestContext.getModelService();
    ConsumesOutputStream download = model.exportObjectToStream(object, fileName, addTopDirectory, pathPartials);
    return new StreamResponse(download);
  }

  public static StreamResponse download(RequestContext requestContext, LiteRODAObject lite, String fileName, boolean addTopDirectory,
                                        String... pathPartials)
          throws GenericException, RequestNotValidException, NotFoundException, AuthorizationDeniedException {
    ModelService model = requestContext.getModelService();
    ConsumesOutputStream download = model.exportObjectToStream(lite, fileName, addTopDirectory, pathPartials);
    return new StreamResponse(download);
  }

  /**
   * Returns valid start (pair first element) and limit (pair second element)
   * paging parameters defaulting to start = 0 and limit = 100 if none or invalid
   * values are provided.
   */
  public static Pair<Integer, Integer> processPagingParams(String start, String limit) {
    Integer startInteger;
    Integer limitInteger;
    try {
      startInteger = Integer.parseInt(start);
      if (startInteger < 0) {
        startInteger = 0;
      }
    } catch (NumberFormatException e) {
      startInteger = 0;
    }
    try {
      limitInteger = Integer.parseInt(limit);
      if (limitInteger < 0) {
        limitInteger = 100;
      }
    } catch (NumberFormatException e) {
      limitInteger = 100;
    }

    return Pair.of(startInteger, limitInteger);
  }

  private ApiUtils() {
    // empty constructor
  }
}
