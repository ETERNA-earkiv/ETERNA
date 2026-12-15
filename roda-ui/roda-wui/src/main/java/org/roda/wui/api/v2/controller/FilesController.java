/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.wui.api.v2.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.roda.core.RodaCoreFactory;
import org.roda.core.common.DownloadSelection;
import org.roda.core.data.common.RodaConstants;
import org.roda.core.data.exceptions.GenericException;
import org.roda.core.data.exceptions.RequestNotValidException;
import org.roda.core.data.exceptions.RODAException;
import org.roda.core.data.v2.StreamResponse;
import org.roda.core.data.v2.file.CreateFolderRequest;
import org.roda.core.data.v2.file.DownloadRefusal;
import org.roda.core.data.v2.file.MoveFilesRequest;
import org.roda.core.data.v2.file.PreparedDownloadResponse;
import org.roda.core.data.v2.file.RenameFolderRequest;
import org.roda.core.data.v2.generics.DeleteRequest;
import org.roda.core.data.v2.generics.LongResponse;
import org.roda.core.data.v2.generics.select.SelectedItemsRequest;
import org.roda.core.data.v2.index.CountRequest;
import org.roda.core.data.v2.index.FindRequest;
import org.roda.core.data.v2.index.IndexResult;
import org.roda.core.data.v2.index.IndexedFileRequest;
import org.roda.core.data.v2.index.SuggestRequest;
import org.roda.core.data.v2.index.select.SelectedItems;
import org.roda.core.data.v2.index.select.SelectedItemsList;
import org.roda.core.data.v2.ip.File;
import org.roda.core.data.v2.ip.IndexedAIP;
import org.roda.core.data.v2.ip.IndexedFile;
import org.roda.core.data.v2.ip.IndexedRepresentation;
import org.roda.core.data.v2.ip.metadata.TechnicalMetadataInfos;
import org.roda.core.data.v2.jobs.Job;
import org.roda.core.model.utils.UserUtility;
import org.roda.core.storage.ContentPayload;
import org.roda.core.storage.RangeConsumesOutputStream;
import org.roda.core.storage.fs.FSPathContentPayload;
import org.roda.core.storage.utils.RODAInstanceUtils;
import org.roda.core.util.IdUtils;
import org.roda.wui.api.v2.exceptions.RESTException;
import org.roda.wui.api.v2.exceptions.model.ErrorResponseMessage;
import org.roda.wui.api.v2.services.DownloadSelectionService;
import org.roda.wui.api.v2.services.FilesService;
import org.roda.wui.api.v2.services.IndexService;
import org.roda.wui.api.v2.services.PreparedDownload;
import org.roda.wui.api.v2.utils.ApiUtils;
import org.roda.wui.api.v2.utils.CommonServicesUtils;
import org.roda.wui.client.services.FileRestService;
import org.roda.wui.common.RequestControllerAssistant;
import org.roda.wui.common.model.RequestContext;
import org.roda.wui.common.utils.RequestUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequestMapping(path = "/api/v2/files")
public class FilesController implements FileRestService, Exportable {

  @Autowired
  HttpServletRequest request;

  @Autowired
  FilesService filesService;

  @Autowired
  IndexService indexService;

  @Autowired
  RequestHandler requestHandler;

  @Autowired
  DownloadSelectionService downloadSelectionService;

  @PostMapping(path = "/download/prepare", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(summary = "Requests a download of selected files", description = "Expands and validates a selection of files and, if it is deliverable, issues a token that can be used to download the selection as a zip; a selection that is refused for its size or for undeliverable content comes back as a refusal in the same response", responses = {
    @ApiResponse(responseCode = "200", description = "A token, or a refusal", content = @Content(schema = @Schema(implementation = PreparedDownloadResponse.class))),
    @ApiResponse(responseCode = "400", description = "The selection was not valid", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "403", description = "Forbidden", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class)))})
  public PreparedDownloadResponse requestSelectedFilesDownload(@RequestBody SelectedItemsRequest selected) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<PreparedDownloadResponse>() {
      @Override
      public PreparedDownloadResponse process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_SELECTED_PARAM, selected);
        SelectedItems<IndexedFile> selection = CommonServicesUtils.convertSelectedItems(selected, IndexedFile.class);

        List<IndexedFile> files = DownloadSelection.expand(requestContext.getIndexService(), selection);
        PreparedDownload prepared = new PreparedDownload(requestContext.getUser().getName(),
          requestContext.getRequest() == null ? null : requestContext.getRequest().getReason(), files);

        if (files.isEmpty()) {
          return new PreparedDownloadResponse(DownloadRefusal.noFiles(), 0, 0);
        }

        // All or nothing, and on the expanded list rather than the selection:
        // a filter may resolve to more files than the permission check's own
        // query would see, and a partial disclosure that looks complete is the
        // worst possible outcome.
        controllerAssistant.checkObjectPermissions(requestContext.getUser(),
          SelectedItemsList.create(IndexedFile.class, prepared.fileUUIDs()));

        // deliberately not audited as a disclosure, on the same reasoning as
        // the check endpoint: preparing hands nothing out, and the request can
        // still be refused below. The selection itself is on the entry either
        // way, and the UUIDs of what was actually delivered are recorded by the
        // download endpoint from this very list

        // a refusal is part of the ordinary response rather than an HTTP error,
        // so that the client can tell the reasons apart and name the numbers
        // behind them
        Optional<DownloadRefusal> refusal = DownloadSelection.checkFileCount(files)
          .or(() -> DownloadSelection.checkDeliverability(files));
        if (refusal.isPresent()) {
          return new PreparedDownloadResponse(refusal.get(), files.size(), prepared.totalSize());
        }

        String token = downloadSelectionService.prepareDownload(prepared);
        return new PreparedDownloadResponse(token, files.size(), prepared.totalSize());
      }
    });
  }

  @GetMapping(path = "/download/prepared/{token}/check", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(summary = "Checks whether a prepared download can still be delivered", description = "Revalidates a token without delivering anything, so that the client can show a refusal instead of navigating the browser to a download that will fail", responses = {
    @ApiResponse(responseCode = "200", description = "The token, or a refusal", content = @Content(schema = @Schema(implementation = PreparedDownloadResponse.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "403", description = "Forbidden", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "404", description = "Unknown, expired or foreign token", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class)))})
  public PreparedDownloadResponse checkPreparedDownload(
    @Parameter(description = "The token issued when the download was prepared", required = true) @PathVariable(name = "token") String token) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<PreparedDownloadResponse>() {
      @Override
      public PreparedDownloadResponse process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_DOWNLOAD_TOKEN_PARAM, token);

        PreparedDownload prepared = downloadSelectionService.retrievePreparedDownload(token,
          requestContext.getUser().getName());

        // deliberately not audited as a disclosure: a check hands nothing out,
        // and an entry per check would bury the entries that record an actual
        // download
        controllerAssistant.checkObjectPermissions(requestContext.getUser(),
          SelectedItemsList.create(IndexedFile.class, prepared.fileUUIDs()));

        Optional<DownloadRefusal> refusal = DownloadSelection.checkDeliverability(prepared.files());
        if (refusal.isPresent()) {
          return new PreparedDownloadResponse(refusal.get(), prepared.files().size(), prepared.totalSize());
        }

        return new PreparedDownloadResponse(token, prepared.files().size(), prepared.totalSize());
      }
    });
  }

  @GetMapping(path = "/download/prepared/{token}", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  @Operation(summary = "Downloads a prepared selection of files", description = "Streams a previously prepared selection of files as a zip containing file content only", responses = {
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = StreamingResponseBody.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "403", description = "Forbidden", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "404", description = "Unknown, expired or foreign token", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class)))})
  public ResponseEntity<StreamingResponseBody> downloadPreparedSelection(
    @Parameter(description = "The token issued when the download was prepared", required = true) @PathVariable(name = "token") String token) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<ResponseEntity<StreamingResponseBody>>() {
      @Override
      public ResponseEntity<StreamingResponseBody> process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_DOWNLOAD_TOKEN_PARAM, token);

        // an unknown token, an expired one and one issued to another user are
        // all a 404: the token must not become a way around the permission
        // check, nor a way to probe for other users' downloads
        PreparedDownload prepared = downloadSelectionService.retrievePreparedDownload(token,
          requestContext.getUser().getName());

        // browser navigation cannot send the x-request-reason header, so the
        // reason from the preparing request is reused rather than leaving the
        // entry that records the actual disclosure without one
        if (requestContext.getRequest() != null && StringUtils.isBlank(requestContext.getRequest().getReason())) {
          requestContext.getRequest().setReason(prepared.reason());
        }

        // permissions may have been revoked since the token was issued
        controllerAssistant.checkObjectPermissions(requestContext.getUser(),
          SelectedItemsList.create(IndexedFile.class, prepared.fileUUIDs()));

        // the client checks this before it navigates, so getting here means the
        // referenced content went away in between — or that the URL was
        // followed directly. Either way, failing outright is better than the
        // truncated zip under status 200 that a mid-stream failure delivers.
        Optional<DownloadRefusal> refusal = DownloadSelection.checkDeliverability(prepared.files());
        if (refusal.isPresent()) {
          throw new GenericException("The content of " + refusal.get().getUndeliverableFileCount() + " of the "
            + prepared.files().size() + " prepared files can no longer be delivered");
        }

        // last, once nothing can refuse the request any more: the parameters go
        // to the log whatever the outcome, so recording them any earlier would
        // enter a list of UUIDs as disclosed that a revoked permission or
        // vanished content then kept from being handed out
        auditDisclosedFiles(controllerAssistant, prepared);

        StreamResponse response = DownloadSelection.createZipStreamResponse(requestContext.getModelService(),
          requestContext.getIndexService(), prepared.files());
        return ApiUtils.okResponseWithEncodedFileName(response);
      }
    });
  }

  /**
   * Records which records were disclosed. Logging the selection is not enough:
   * a filter cannot be reconstructed once the index has changed, and the audit
   * question is "which records were handed out?".
   * <p>
   * Belongs to the delivery endpoint alone, and there only once every check has
   * passed. Preparing and checking a download hand nothing out, and an entry
   * that names UUIDs as disclosed is a claim that they were.
   */
  private static void auditDisclosedFiles(RequestControllerAssistant controllerAssistant, PreparedDownload prepared) {
    controllerAssistant.addParameters(RodaConstants.CONTROLLER_FILE_UUIDS_PARAM, prepared.fileUUIDs(),
      RodaConstants.CONTROLLER_FILE_COUNT_PARAM, prepared.files().size(), RodaConstants.CONTROLLER_TOTAL_SIZE_PARAM,
      prepared.totalSize());
  }

  @RequestMapping(path = "{uuid}/preview", method = RequestMethod.GET, produces = {
    MediaType.APPLICATION_OCTET_STREAM_VALUE})
  @Operation(summary = "Previews a file", description = "Previews a particular file using streaming capabilities", responses = {
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = StreamingResponseBody.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "404", description = "Not found", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class)))})
  public ResponseEntity<StreamingResponseBody> previewBinary(
    @Parameter(description = "The UUID of the existing file", required = true) @PathVariable(name = "uuid") String fileUUID,
    @Parameter(description = "Serve the file inline (sandboxed) instead of as an attachment") @RequestParam(name = RodaConstants.API_QUERY_PARAM_INLINE, required = false, defaultValue = "false") boolean inline,
    @RequestHeader HttpHeaders headers) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<ResponseEntity<StreamingResponseBody>>() {
      @Override
      public ResponseEntity<StreamingResponseBody> process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setRelatedObjectId(fileUUID);
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_FILE_UUID_PARAM, fileUUID);
        List<String> fileFields = new ArrayList<>(RodaConstants.FILE_FIELDS_TO_RETURN);
        fileFields.add(RodaConstants.FILE_ISDIRECTORY);
        IndexedFile file = indexService.retrieve(IndexedFile.class, fileUUID, fileFields);
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), file);

        RangeConsumesOutputStream stream = filesService.retrieveAIPRepresentationRangeStream(requestContext, file);
        return ApiUtils.rangeResponse(headers, stream, inline);
      }
    });
  }

  @RequestMapping(path = "{uuid}/download", method = RequestMethod.GET, produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  @Operation(summary = "Downloads file", description = "Download a particular file", responses = {
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = StreamingResponseBody.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "404", description = "Not found", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class)))})
  public ResponseEntity<StreamingResponseBody> downloadBinary(
    @Parameter(description = "The UUID of the existing file", required = true) @PathVariable(name = "uuid") String fileUUID) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<ResponseEntity<StreamingResponseBody>>() {
      @Override
      public ResponseEntity<StreamingResponseBody> process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setRelatedObjectId(fileUUID);
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_FILE_UUID_PARAM, fileUUID);
        List<String> fileFields = new ArrayList<>(RodaConstants.FILE_FIELDS_TO_RETURN);
        fileFields.add(RodaConstants.FILE_ISDIRECTORY);
        IndexedFile file = indexService.retrieve(IndexedFile.class, fileUUID, fileFields);
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), file);

        StreamResponse response = filesService.retrieveAIPRepresentationFile(requestContext, file);

        return ApiUtils.okResponse(response);
      }
    });
  }

  @GetMapping(path = "/{id}/metadata/preservation/html", produces = MediaType.TEXT_HTML_VALUE)
  @Operation(summary = "Retrieves file technical metadata", description = "Retrieves the technical metadata with the visualization template applied and internationalized", responses = {
    @ApiResponse(responseCode = "200", description = "Returns an object ", content = @Content(schema = @Schema(implementation = ResponseEntity.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized access", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "403", description = "Forbidden", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "404", description = "Not found", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),})
  ResponseEntity<StreamingResponseBody> retrievePreservationMetadataHTML(
    @Parameter(description = "The File identifier", required = true) @PathVariable(name = "id") String fileId,
    @Parameter(description = "The language to be used for internationalization", content = @Content(schema = @Schema(defaultValue = "en", implementation = String.class))) @RequestParam(name = "lang", defaultValue = "en", required = false) String localeString) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<ResponseEntity<StreamingResponseBody>>() {
      @Override
      public ResponseEntity<StreamingResponseBody> process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_FILE_ID_PARAM, fileId);
        // check object permissions
        IndexedFile indexedFile = requestContext.getIndexService().retrieve(IndexedFile.class, fileId,
          RodaConstants.FILE_FIELDS_TO_RETURN);
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), indexedFile);
        // delegate
        StreamResponse streamResponse = filesService.retrieveFilePreservationHTML(requestContext, indexedFile,
          localeString);
        return ApiUtils.okResponse(streamResponse);
      }
    });
  }

  @GetMapping(path = "/{id}/metadata/preservation/download", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  @Operation(summary = "Download technical metadata file", description = "Download the technical metadata file", responses = {
    @ApiResponse(responseCode = "200", description = "Returns an object ", content = @Content(schema = @Schema(implementation = ResponseEntity.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized access", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "403", description = "Forbidden", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "404", description = "Not found", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),})
  ResponseEntity<StreamingResponseBody> retrievePreservationMetadataFile(
    @Parameter(description = "The File identifier", required = true) @PathVariable(name = "id") String fileId) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<ResponseEntity<StreamingResponseBody>>() {
      @Override
      public ResponseEntity<StreamingResponseBody> process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_FILE_ID_PARAM, fileId);
        // check object permissions
        IndexedFile indexedFile = requestContext.getIndexService().retrieve(IndexedFile.class, fileId,
          RodaConstants.FILE_FIELDS_TO_RETURN);

        controllerAssistant.checkObjectPermissions(requestContext.getUser(), indexedFile);

        // delegate
        StreamResponse streamResponse = filesService.retrieveFilePreservationFile(requestContext, indexedFile);
        return ApiUtils.okResponse(streamResponse);
      }
    });
  }

  @Override
  public IndexedFile findByUuid(String uuid, String localeString) {
    return indexService.retrieve(IndexedFile.class, uuid, new ArrayList<>());
  }

  @Override
  public IndexResult<IndexedFile> find(@RequestBody FindRequest findRequest, String localeString) {
    return indexService.find(IndexedFile.class, findRequest, localeString);
  }

  @Override
  public LongResponse count(@RequestBody CountRequest countRequest) {
    RequestContext requestContext = RequestUtils.parseHTTPRequest(request);
    if (UserUtility.hasPermissions(requestContext.getUser(), RodaConstants.PERMISSION_METHOD_FIND_FILE)) {
      return new LongResponse(indexService.count(IndexedFile.class, countRequest));
    } else {
      return new LongResponse(-1L);
    }
  }

  @Override
  public List<String> suggest(@RequestBody SuggestRequest suggestRequest) {
    return indexService.suggest(suggestRequest, IndexedFile.class);
  }

  @Override
  public IndexedFile retrieveIndexedFileViaRequest(@RequestBody IndexedFileRequest indexedFileRequest) {
    String uuid = IdUtils.getFileId(indexedFileRequest.getAipId(), indexedFileRequest.getRepresentationId(),
      indexedFileRequest.getDirectoryPaths(), indexedFileRequest.getFileId());
    // retrieve checks permissions
    IndexedFile retrieve = indexService.retrieve(IndexedFile.class, uuid, new ArrayList<>());
    // TODO Review if a check role is needed
    return requestHandler.processRequestWithoutCheckRoles(new RequestHandler.RequestProcessor<IndexedFile>() {
      @Override
      public IndexedFile process(RequestContext requestContext, RequestControllerAssistant controllerAssistant)
        throws RODAException, RESTException {
        if (retrieve.isReference()) {
          retrieve.setAvailable(filesService.isShallowFileAvailable(retrieve));
        } else {
          retrieve.setAvailable(true);
        }

        RodaConstants.DistributedModeType distributedModeType = RodaCoreFactory.getDistributedModeType();

        if (RODAInstanceUtils.isConfiguredAsDistributedMode()
          && RodaConstants.DistributedModeType.CENTRAL.equals(distributedModeType)) {
          boolean isLocalInstance = retrieve.getInstanceId().equals(RODAInstanceUtils.getLocalInstanceIdentifier());
          filesService.retrieveDistributedInstanceName(requestContext, retrieve.getInstanceId(), isLocalInstance)
            .ifPresent(retrieve::setInstanceName);
          retrieve.setLocalInstance(isLocalInstance);
        }

        return retrieve;
      }
    });
  }

  @Override
  public Job moveFileToFolder(@RequestBody MoveFilesRequest moveFilesRequest) {
    return requestHandler.processRequestWithTransaction(new RequestHandler.RequestProcessor<Job>() {
      @Override
      public Job process(RequestContext requestContext, RequestControllerAssistant controllerAssistant)
        throws RODAException, RESTException {
        controllerAssistant.setRelatedObjectId(moveFilesRequest.getAipId());
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_AIP_ID_PARAM, moveFilesRequest.getAipId(),
          RodaConstants.CONTROLLER_REPRESENTATION_ID_PARAM, moveFilesRequest.getRepresentationId(),
          RodaConstants.CONTROLLER_FILES_PARAM, moveFilesRequest.getItemsToMove(), RodaConstants.CONTROLLER_FILE_PARAM,
          moveFilesRequest.getFileUUIDtoMove(), RodaConstants.CONTROLLER_DETAILS_PARAM, moveFilesRequest.getDetails());
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), moveFilesRequest.getItemsToMove());

        IndexedAIP destinationAIP = requestContext.getIndexService().retrieve(IndexedAIP.class,
          moveFilesRequest.getAipId(), RodaConstants.AIP_PERMISSIONS_FIELDS_TO_RETURN);
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), destinationAIP);

        // delegate
        return filesService.moveFiles(requestContext, moveFilesRequest);
      }
    });
  }

  @Override
  public Job deleteFiles(@RequestBody DeleteRequest deleteRequest) {
    return requestHandler.processRequestWithTransaction(new RequestHandler.RequestProcessor<Job>() {
      @Override
      public Job process(RequestContext requestContext, RequestControllerAssistant controllerAssistant)
        throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_SELECTED_PARAM, deleteRequest.getItemsToDelete(),
          RodaConstants.CONTROLLER_DETAILS_PARAM, deleteRequest.getDetails());
        controllerAssistant.checkObjectPermissions(requestContext.getUser(),
          CommonServicesUtils.convertSelectedItems(deleteRequest.getItemsToDelete(), IndexedFile.class));
        return filesService.deleteFiles(requestContext.getUser(), deleteRequest);
      }
    });
  }

  @Override
  public IndexedFile renameFolder(@RequestBody RenameFolderRequest renameFolderRequest) {
    return requestHandler.processRequestWithTransaction(new RequestHandler.RequestProcessor<IndexedFile>() {
      @Override
      public IndexedFile process(RequestContext requestContext, RequestControllerAssistant controllerAssistant)
        throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_FILE_UUID_PARAM, renameFolderRequest.getFolderUUID(),
          RodaConstants.CONTROLLER_FOLDERNAME_PARAM, renameFolderRequest.getRenameTo(),
          RodaConstants.CONTROLLER_DETAILS_PARAM, renameFolderRequest.getDetails());
        IndexedFile folder = requestContext.getIndexService().retrieve(IndexedFile.class,
          renameFolderRequest.getFolderUUID(), RodaConstants.FILE_FIELDS_TO_RETURN);
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), folder);

        // delegate
        return filesService.renameFolder(requestContext, folder, renameFolderRequest.getRenameTo(),
          renameFolderRequest.getDetails());
      }
    });
  }

  @Override
  public Job identifyFileFormat(@RequestBody SelectedItemsRequest selected) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<Job>() {
      @Override
      public Job process(RequestContext requestContext, RequestControllerAssistant controllerAssistant)
        throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_SELECTED_PARAM, selected);
        SelectedItems<IndexedFile> indexedFileSelectedItems = CommonServicesUtils.convertSelectedItems(selected,
          IndexedFile.class);
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), indexedFileSelectedItems);

        // delegate
        return filesService.createFormatIdentificationJob(requestContext.getUser(), indexedFileSelectedItems);
      }
    });
  }

  @PostMapping(path = "/upload", produces = MediaType.APPLICATION_JSON_VALUE)
  @ResponseStatus(HttpStatus.CREATED)
  @Operation(summary = "Uploads a file under a representation", description = "Creates a new file resource under a representation", responses = {
    @ApiResponse(responseCode = "201", description = "File resource created", content = @Content(schema = @Schema(implementation = IndexedFile.class))),
    @ApiResponse(responseCode = "409", description = "Already exists", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class)))})
  public File uploadFileResource(
    @Parameter(description = "The AIP identifier") @RequestParam(name = "aip-id") String aipId,
    @Parameter(description = "The Representation identifier") @RequestParam(name = "representation-id") String representationId,
    @Parameter(description = "The parent directory where the File will be placed") @RequestParam(name = "folder", required = false) List<String> directories,
    @Parameter(description = "Reason why upload the file") @RequestParam(name = "details", required = false) String details,
    @Parameter(content = @Content(mediaType = "multipart/form-data", schema = @Schema(implementation = MultipartFile.class)), description = "Multipart file") @RequestPart(value = "resource") MultipartFile resource) {
    return requestHandler.processRequestWithTransaction(new RequestHandler.RequestProcessor<File>() {
      @Override
      public File process(RequestContext requestContext, RequestControllerAssistant controllerAssistant)
        throws RODAException, RESTException {
        String fileName = resource.getOriginalFilename();
        controllerAssistant.setRelatedObjectId(aipId);
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_AIP_ID_PARAM, aipId,
          RodaConstants.CONTROLLER_REPRESENTATION_ID_PARAM, representationId,
          RodaConstants.CONTROLLER_DIRECTORY_PATH_PARAM, directories, RodaConstants.CONTROLLER_FILE_ID_PARAM, fileName,
          RodaConstants.CONTROLLER_DETAILS_PARAM, details);
        // delegate
        IndexedAIP aip = requestContext.getIndexService().retrieve(IndexedAIP.class, aipId,
          RodaConstants.AIP_PERMISSIONS_FIELDS_TO_RETURN);
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), aip);

        // check state
        controllerAssistant.checkAIPState(aip);

        // check if AIP is in a disposal confirmation
        controllerAssistant.checkIfAIPIsUnderADisposalPolicy(aip);

        // delegate
        try {
          Path file = Files.createTempFile("descriptive", ".tmp");
          Files.copy(resource.getInputStream(), file, StandardCopyOption.REPLACE_EXISTING);
          ContentPayload payload = new FSPathContentPayload(file);
          return filesService.createFile(requestContext, aipId, representationId, directories, fileName, payload,
            details);
        } catch (IOException e) {
          throw new RESTException(e);
        }
      }
    });
  }

  @Override
  public IndexedFile createFolderUnderRepresentation(@RequestBody CreateFolderRequest createFolderRequest) {
    return requestHandler.processRequestWithTransaction(new RequestHandler.RequestProcessor<IndexedFile>() {
      @Override
      public IndexedFile process(RequestContext requestContext, RequestControllerAssistant controllerAssistant)
        throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_AIP_ID_PARAM, createFolderRequest.getAipId(),
          RodaConstants.CONTROLLER_REPRESENTATION_ID_PARAM, createFolderRequest.getRepresentationId(),
          RodaConstants.CONTROLLER_FILE_UUID_PARAM, createFolderRequest.getFolderUUID(),
          RodaConstants.CONTROLLER_FOLDERNAME_PARAM, createFolderRequest.getName(),
          RodaConstants.CONTROLLER_DETAILS_PARAM, createFolderRequest.getDetails());
        IndexedRepresentation indexedRepresentation = requestContext.getIndexService().retrieve(
          IndexedRepresentation.class,
          IdUtils.getRepresentationId(createFolderRequest.getAipId(), createFolderRequest.getRepresentationId()),
          RodaConstants.REPRESENTATION_FIELDS_TO_RETURN);

        controllerAssistant.checkObjectPermissions(requestContext.getUser(), indexedRepresentation);

        // delegate
        return filesService.createFolder(requestContext, indexedRepresentation, createFolderRequest);
      }
    });
  }

  @Override
  public List<String> retrieveFileRuleProperties() {
    return requestHandler.processRequestWithoutCheckRoles(new RequestHandler.RequestProcessor<List<String>>() {
      @Override
      public List<String> process(RequestContext requestContext, RequestControllerAssistant controllerAssistant)
        throws RODAException, RESTException {
        return filesService.getConfigurationFileRules(requestContext.getUser());
      }
    });
  }

  @Override
  public ResponseEntity<StreamingResponseBody> exportToCSV(String findRequestString) {
    // delegate
    return ApiUtils
      .okResponse(indexService.exportToCSV(findRequestString, IndexedFile.class));
  }

  @GetMapping(path = "/{uuid}/metadata/technical/{typeId}/html", produces = MediaType.TEXT_HTML_VALUE)
  @Operation(summary = "Retrieves technical metadata", description = "Retrieves the technical metadata with the visualization template applied and internationalized", responses = {
    @ApiResponse(responseCode = "200", description = "Returns an object ", content = @Content(schema = @Schema(implementation = ResponseEntity.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized access", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "403", description = "Forbidden", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "404", description = "Not found", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),})
  ResponseEntity<StreamingResponseBody> retrieveFileTechnicalMetadataHTML(
    @Parameter(description = "The file identifier", required = true) @PathVariable(name = "uuid") String fileUUID,
    @Parameter(description = "The technical metadata type identifier", required = true) @PathVariable(name = "typeId") String typeId,
    @Parameter(description = "The version identifier") @RequestParam(name = "versionId", required = false) String versionId,
    @Parameter(description = "The language to be used for internationalization", content = @Content(schema = @Schema(defaultValue = "en", implementation = String.class))) @RequestParam(name = "lang", defaultValue = "en", required = false) String localeString) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<ResponseEntity<StreamingResponseBody>>() {
      @Override
      public ResponseEntity<StreamingResponseBody> process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_FILE_ID_PARAM, fileUUID);
        IndexedFile file = requestContext.getIndexService().retrieve(IndexedFile.class, fileUUID, List.of());
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), file);
        return ApiUtils.okResponse(
          filesService.retrieveFileTechnicalMetadataHTML(requestContext, file, typeId, versionId, localeString));
      }
    });
  }

  @Override
  public TechnicalMetadataInfos retrieveTechnicalMetadataInfos(String fileUUID, String localeString) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<TechnicalMetadataInfos>() {
      @Override
      public TechnicalMetadataInfos process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_FILE_ID_PARAM, fileUUID);
        IndexedFile file = requestContext.getIndexService().retrieve(IndexedFile.class, fileUUID, List.of());
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), file);
        return filesService.retrieveFileTechnicalMetadataInfos(requestContext, file, localeString);
      }
    });
  }

  @GetMapping(path = "/{uuid}/metadata/technical/{typeId}/download", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  @Operation(summary = "Download technical metadata file", description = "Download the techinal metadata file", responses = {
    @ApiResponse(responseCode = "200", description = "Returns an object ", content = @Content(schema = @Schema(implementation = ResponseEntity.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized access", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "403", description = "Forbidden", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "404", description = "Not found", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),})
  ResponseEntity<StreamingResponseBody> retrieveTechnicalMetadataFile(
    @Parameter(description = "The File identifier", required = true) @PathVariable(name = "uuid") String fileUUID,
    @Parameter(description = "The technical metadata type identifier", required = true) @PathVariable(name = "typeId") String typeId,
    @Parameter(description = "The version identifier") @RequestParam(name = "versionId", required = false) String versionId) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<ResponseEntity<StreamingResponseBody>>() {
      @Override
      public ResponseEntity<StreamingResponseBody> process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_FILE_ID_PARAM, fileUUID);
        // check object permissions
        IndexedFile indexedFile = requestContext.getIndexService().retrieve(IndexedFile.class, fileUUID,
          RodaConstants.FILE_FIELDS_TO_RETURN);

        controllerAssistant.checkObjectPermissions(requestContext.getUser(), indexedFile);

        // delegate
        StreamResponse streamResponse = filesService.retrieveFileTechnicalMetadata(requestContext, indexedFile, typeId,
          versionId);
        return ApiUtils.okResponse(streamResponse);
      }
    });
  }
  @GetMapping(path = "/{uuid}/preview/html/xslts", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(summary = "Lists available XSLT stylesheets for a file", description = "Returns all XSLT stylesheets available for the given XML file, from AIP documentation and global config.", responses = {
    @ApiResponse(responseCode = "200", description = "Returns list of available XSLTs"),
    @ApiResponse(responseCode = "401", description = "Unauthorized access", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class)))})
  ResponseEntity<List<Map<String, String>>> listAvailableXslts(
    @Parameter(description = "The file UUID", required = true) @PathVariable(name = "uuid") String fileUUID) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<ResponseEntity<List<Map<String, String>>>>() {
      @Override
      public ResponseEntity<List<Map<String, String>>> process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setRelatedObjectId(fileUUID);
        controllerAssistant.setParameters(RodaConstants.CONTROLLER_FILE_UUID_PARAM, fileUUID);
        List<String> fileFields = new ArrayList<>(RodaConstants.FILE_FIELDS_TO_RETURN);
        fileFields.add(RodaConstants.FILE_ISDIRECTORY);
        IndexedFile file = indexService.retrieve(IndexedFile.class, fileUUID, fileFields);
        controllerAssistant.setRelatedAipId(file.getAipId());
        controllerAssistant.addParameters(RodaConstants.CONTROLLER_AIP_ID_PARAM, file.getAipId());
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), file);
        List<Map<String, String>> xslts = filesService.listAvailableXslts(requestContext, file);
        return ResponseEntity.ok(xslts);
      }
    });
  }

  @GetMapping(path = "/{uuid}/preview/html", produces = MediaType.TEXT_HTML_VALUE)
  @Operation(summary = "Renders file content as HTML", description = "Applies XSLT stylesheet to XML file content and returns rendered HTML. Returns 404 if no matching stylesheet is configured for the XML namespace.", responses = {
    @ApiResponse(responseCode = "200", description = "Returns rendered HTML", content = @Content(schema = @Schema(implementation = ResponseEntity.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized access", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "404", description = "No stylesheet found for this file type", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class)))})
  ResponseEntity<StreamingResponseBody> renderXmlWithXslt(
    @Parameter(description = "The file UUID", required = true) @PathVariable(name = "uuid") String fileUUID,
    @Parameter(description = "The language for internationalization") @RequestParam(name = "lang", defaultValue = "en", required = false) String localeString,
    @Parameter(description = "ID of a specific XSLT to apply") @RequestParam(name = "xslt", required = false) String selectedXsltId) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<ResponseEntity<StreamingResponseBody>>() {
      @Override
      public ResponseEntity<StreamingResponseBody> process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setRelatedObjectId(fileUUID);
        // When the caller does not pin a specific XSLT, FilesService resolves one
        // (filename match, namespace rule, or representation-default). The audit
        // entry records "auto-detect" to make that ambiguity explicit instead of
        // claiming a "default" stylesheet that may not be what was rendered.
        controllerAssistant.setParameters(
          RodaConstants.CONTROLLER_FILE_UUID_PARAM, fileUUID,
          RodaConstants.CONTROLLER_XSLT_ID_PARAM, selectedXsltId != null ? selectedXsltId : "auto-detect",
          RodaConstants.CONTROLLER_LANG_PARAM, localeString);
        List<String> fileFields = new ArrayList<>(RodaConstants.FILE_FIELDS_TO_RETURN);
        fileFields.add(RodaConstants.FILE_ISDIRECTORY);
        IndexedFile file = indexService.retrieve(IndexedFile.class, fileUUID, fileFields);
        controllerAssistant.setRelatedAipId(file.getAipId());
        controllerAssistant.addParameters(RodaConstants.CONTROLLER_AIP_ID_PARAM, file.getAipId());
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), file);
        StreamResponse streamResponse = filesService.retrieveFileContentHTML(requestContext, file, localeString, selectedXsltId);
        return ApiUtils.okResponse(streamResponse);
      }
    });
  }

  @PostMapping(path = "/{uuid}/preview/html/transform", produces = MediaType.TEXT_HTML_VALUE, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @Operation(summary = "Renders file with custom XSLT", description = "Applies a user-provided XSLT stylesheet to the file content and returns rendered HTML.", responses = {
    @ApiResponse(responseCode = "200", description = "Returns rendered HTML", content = @Content(schema = @Schema(implementation = ResponseEntity.class))),
    @ApiResponse(responseCode = "401", description = "Unauthorized access", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class))),
    @ApiResponse(responseCode = "404", description = "File not found", content = @Content(schema = @Schema(implementation = ErrorResponseMessage.class)))})
  ResponseEntity<StreamingResponseBody> renderXmlWithLocalXslt(
    @Parameter(description = "The file UUID", required = true) @PathVariable(name = "uuid") String fileUUID,
    @Parameter(description = "The language for internationalization") @RequestParam(name = "lang", defaultValue = "en", required = false) String localeString,
    @Parameter(content = @Content(mediaType = "multipart/form-data", schema = @Schema(implementation = MultipartFile.class)), description = "XSLT stylesheet file") @RequestPart(value = "xslt") MultipartFile xsltFile) {
    return requestHandler.processRequest(new RequestHandler.RequestProcessor<ResponseEntity<StreamingResponseBody>>() {
      @Override
      public ResponseEntity<StreamingResponseBody> process(RequestContext requestContext,
        RequestControllerAssistant controllerAssistant) throws RODAException, RESTException {
        controllerAssistant.setRelatedObjectId(fileUUID);
        controllerAssistant.setParameters(
          RodaConstants.CONTROLLER_FILE_UUID_PARAM, fileUUID,
          RodaConstants.CONTROLLER_XSLT_FILENAME_PARAM, xsltFile.getOriginalFilename(),
          RodaConstants.CONTROLLER_XSLT_SIZE_PARAM, xsltFile.getSize(),
          RodaConstants.CONTROLLER_LANG_PARAM, localeString);
        List<String> fileFields = new ArrayList<>(RodaConstants.FILE_FIELDS_TO_RETURN);
        fileFields.add(RodaConstants.FILE_ISDIRECTORY);
        IndexedFile file = indexService.retrieve(IndexedFile.class, fileUUID, fileFields);
        controllerAssistant.setRelatedAipId(file.getAipId());
        controllerAssistant.addParameters(RodaConstants.CONTROLLER_AIP_ID_PARAM, file.getAipId());
        controllerAssistant.checkObjectPermissions(requestContext.getUser(), file);

        // Validate XSLT file size (max 1 MB)
        long maxXsltSize = 1024 * 1024;
        if (xsltFile.getSize() > maxXsltSize) {
          throw new RequestNotValidException("XSLT file exceeds maximum size of 1 MB");
        }

        // Validate that the uploaded file is an XSLT stylesheet (not just any XML).
        try (InputStream validationStream = xsltFile.getInputStream()) {
          XMLInputFactory xmlFactory = XMLInputFactory.newInstance();
          xmlFactory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
          xmlFactory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
          XMLStreamReader xmlReader = xmlFactory.createXMLStreamReader(validationStream);
          boolean xsltRootFound = false;
          while (xmlReader.hasNext()) {
            if (xmlReader.next() == XMLStreamReader.START_ELEMENT) {
              xsltRootFound = "http://www.w3.org/1999/XSL/Transform".equals(xmlReader.getNamespaceURI())
                && ("stylesheet".equals(xmlReader.getLocalName())
                  || "transform".equals(xmlReader.getLocalName()));
              break;
            }
          }
          xmlReader.close();
          if (!xsltRootFound) {
            throw new RequestNotValidException("Uploaded file must be an XSLT stylesheet");
          }
        } catch (RequestNotValidException e) {
          throw e;
        } catch (Exception e) {
          throw new RequestNotValidException("Uploaded file must be valid XML");
        }

        try {
          StreamResponse streamResponse = filesService.retrieveFileContentHTMLWithCustomXslt(
            requestContext, file, xsltFile.getInputStream(), localeString);
          return ApiUtils.okResponse(streamResponse);
        } catch (java.io.IOException e) {
          throw new RESTException(e);
        }
      }
    });
  }

}
