/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.core.plugins.base.originalmets;

import jakarta.xml.bind.JAXBException;
import java.io.File;
import java.io.InputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.concurrent.locks.ReentrantLock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.xml.datatype.DatatypeConfigurationException;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.roda.core.RodaCoreFactory;
import org.roda.core.data.common.RodaConstants;
import org.roda.core.data.exceptions.AlreadyExistsException;
import org.roda.core.data.exceptions.AuthorizationDeniedException;
import org.roda.core.data.exceptions.GenericException;
import org.roda.core.data.exceptions.NotFoundException;
import org.roda.core.data.exceptions.RequestNotValidException;
import org.roda.core.data.utils.JsonUtils;
import org.roda.core.data.v2.ip.AIP;
import org.roda.core.data.v2.ip.Representation;
import org.roda.core.data.v2.ip.StoragePath;
import org.roda.core.data.v2.ip.metadata.DescriptiveMetadata;
import org.roda.core.data.v2.ip.metadata.LinkingIdentifier;
import org.roda.core.data.v2.ip.metadata.PreservationMetadata;
import org.roda.core.model.ModelService;
import org.roda.core.model.utils.ModelUtils;
import org.roda.core.plugins.PluginException;
import org.roda.core.plugins.base.characterization.SiegfriedPlugin;
import org.roda.core.plugins.base.characterization.SiegfriedPluginUtils;
import org.roda.core.storage.DirectResourceAccess;
import org.roda_project.commons_ip.utils.IPException;
import org.roda_project.commons_ip2.mets_v1_12.beans.AmdSecType;
import org.roda_project.commons_ip2.mets_v1_12.beans.DivType;
import org.roda_project.commons_ip2.mets_v1_12.beans.DivType.Fptr;
import org.roda_project.commons_ip2.mets_v1_12.beans.FileType;
import org.roda_project.commons_ip2.mets_v1_12.beans.FileType.FLocat;
import org.roda_project.commons_ip2.mets_v1_12.beans.MdSecType;
import org.roda_project.commons_ip2.mets_v1_12.beans.MdSecType.MdRef;
import org.roda_project.commons_ip2.mets_v1_12.beans.Mets;
import org.roda_project.commons_ip2.mets_v1_12.beans.MetsType;
import org.roda_project.commons_ip2.mets_v1_12.beans.ObjectFactory;
import org.roda_project.commons_ip2.mets_v1_12.beans.MetsType.FileSec;
import org.roda_project.commons_ip2.mets_v1_12.beans.MetsType.FileSec.FileGrp;
import org.roda_project.commons_ip2.mets_v1_12.beans.StructMapType;
import org.roda_project.commons_ip2.model.IPConstants;
import org.roda_project.commons_ip2.model.MetsWrapper;
import org.roda_project.commons_ip2.utils.METSUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.SAXException;

import com.fasterxml.jackson.databind.JsonNode;

import io.jsonwebtoken.lang.Arrays;

/**
 * Updates the original METS file(s) in the AIP
 *
 * @author Paul Hedberg <paul.hedberg@skane.se>
 */
public class UpdateOriginalMETS {

	@FunctionalInterface
	private interface ThrowingRunnable<E extends Exception> {
		void run() throws E;
	}
	
    public static Logger getLog() {
        return LOG;
    }

    public static String getPremisFileType() {
        return PREMIS_FILE_TYPE;
    }

    public static String getRepresentationFilePrefix() {
        return REPRESENTATION_FILE_PREFIX;
    }

    public static String getRelatedpackage() {
        return RELATEDPACKAGES;
    }

    public static String getAncestors() {
        return ANCESTORS;
    }

    public static String getDescendents() {
        return DESCENDENTS;
    }
    
    public static String getStructmapTypePhysical() {
		return STRUCTMAP_TYPE_PHYSICAL;
	}

	public static String getStructmapLabelCsip() {
		return STRUCTMAP_LABEL_CSIP;
	}
	
	public static String getRepresentations() {
		return REPRESENTATIONS;
	}

    private static final Logger LOG = LoggerFactory.getLogger(
        UpdateOriginalMETS.class
    );

    private static final String PREMIS_FILE_TYPE = ".xml";
    private static final String REPRESENTATION_FILE_PREFIX = "urn:roda:premis:representation:";

    private static final String RELATEDPACKAGES = "RELATEDPACKAGES";
    /** Older format: a div with this label below the package div of the CSIP map. */
    private static final String LEGACY_RELATEDPACKAGE = "RelatedPackage";
    private static final String ANCESTORS = "Parent";
    private static final String DESCENDENTS = "Children";
    
    private static final String REPRESENTATION = "Representation";
    private static final String REPRESENTATIONS = "Representations";

	private static final String STRUCTMAP_TYPE_PHYSICAL = "PHYSICAL";
    private static final String STRUCTMAP_LABEL_CSIP = "CSIP";
    
    private static final String HREF_DATA_PREFIX = "data/";
    
    private static final String XML_MIME = "application/xml";
    
    /**
     * Guards every METS read-modify-write sequence. A single reentrant lock is
     * used because one update touches several METS files (representation, root,
     * parents) and per-file locks taken in varying order could deadlock.
     */
    static final ReentrantLock METS_LOCK = new ReentrantLock();

    /**
     * Writes the METS to a temporary file in the same directory, reads it back
     * (schema validated) and only then atomically replaces the original. The
     * temporary file is removed if any step fails.
     */
    static void writeMETS(Mets mets, Path metsPath, boolean rootMETS)
        throws IOException, IPException, JAXBException {
        Path tmp = metsPath.toAbsolutePath().getParent()
            .resolve("." + metsPath.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            METSUtils.marshallMETS(mets, tmp, rootMETS);
            try {
                METSUtils.instantiateMETSFromFile(tmp);
            } catch (SAXException e) {
                throw new IOException("Refusing to replace " + metsPath + " with invalid METS", e);
            }
            try {
                Files.move(tmp, metsPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, metsPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static boolean hrefEquals(MdSecType mdSec, String href) {
        return mdSec.getMdRef() != null && href.equals(mdSec.getMdRef().getHref());
    }

    private static String validatePathComponent(String value, String fieldName) throws RequestNotValidException {
        if (value == null || value.trim().isEmpty()) {
            throw new RequestNotValidException("Invalid " + fieldName + ": value is blank");
        }

        if (!OriginalMETSUtils.isValidPathSegment(value)) {
            throw new RequestNotValidException("Invalid " + fieldName + ": must be a single relative path component");
        }

        return value;
    }

    public static void addPremisToMETS(
        PreservationMetadata pm,
        ModelService modelService) {
    	
        boolean keepOriginalMets = RodaCoreFactory.getProperty(
            RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS,
            false);
        if (!keepOriginalMets) {
            return;
        }

        METS_LOCK.lock();
        try {
            StoragePath aipPath = ModelUtils.getAIPStoragePath(pm.getAipId());

            // ROOT METS
            if (pm.getRepresentationId() == null) {
                Path metsPath = OriginalMETSUtils.metsPath(
                    modelService,
                    aipPath
                );
                
                MetsWrapper metsWrapper = new MetsWrapper(
                    METSUtils.instantiateMETSFromFile(metsPath),
                    metsPath
                );
                
                handleParentAIP(modelService, pm.getAipId(), metsWrapper);
 
                java.io.File file = modelService
                    .getStorage()
                    .getDirectAccess(aipPath)
                    .getPath()
                    .resolve(Path.of(IPConstants.PRESERVATION_FOLDER))
                    .resolve(pm.getId() + PREMIS_FILE_TYPE)
                    .toFile();

                if (file.exists()) {
                    String relativeFilePath =
                        IPConstants.METADATA +
                        java.io.File.separator +
                        IPConstants.PRESERVATION +
                        java.io.File.separator +
                        file.getName();

                    checkAmdSec(metsWrapper);

                    Optional<MdSecType> fileInMets = metsWrapper
                        .getMets()
                        .getAmdSec()
                        .getFirst()
                        .getDigiprovMD()
                        .stream()
                        .filter(m -> hrefEquals(m, relativeFilePath))
                        .findFirst();
                    if (!fileInMets.isPresent()) {
                        addPremisToMETS(
                            relativeFilePath,
                            file,
                            metsWrapper.getMets(),
                            metsPath,
                            true);
                        
                        AIP aip = modelService.retrieveAIP(pm.getAipId());
                        if (aip.getParentId() != null) {
                        	updateLastModDateInParentMETS(
                        			modelService.retrieveAIP(aip.getParentId()),
                            		modelService);
                        } 
                    }
                }

                // REPRESENTATION METS
            } else {
                String safeRepresentationId = validatePathComponent(pm.getRepresentationId(), "representationId");
                Path representationPath = Path.of(
                    IPConstants.REPRESENTATIONS_FOLDER
                ).resolve(Path.of(safeRepresentationId));

                Path metsPath = OriginalMETSUtils.metsPath(
                    modelService,
                    aipPath,
                    representationPath
                );

                AIP aipTemp = modelService.retrieveAIP(pm.getAipId());
                Optional<Representation> rep = aipTemp.getRepresentations().stream().filter(r -> r.getId().equals(safeRepresentationId)).findFirst();
                if (rep.isPresent() && ! new File(metsPath.toString()).exists()) {
                    CreateRepresentationMETS.create(rep.get(), modelService);
                }
                
                MetsWrapper metsWrapper = new MetsWrapper(
                    METSUtils.instantiateMETSFromFile(metsPath),
                    metsPath
                );

                Path subFolders = Path.of("");
                if (pm.getFileDirectoryPath() != null) {
	                subFolders = Path.of(
	                    pm
	                        .getFileDirectoryPath()
	                        .stream()
	                        .map(p -> p)
	                        .collect(Collectors.joining(java.io.File.separator))
	                );
                }

                String fileName = "";
                if (pm.getType().name().equals("FILE")) {
                    fileName = pm.getId() + PREMIS_FILE_TYPE;
                } else if (pm.getType().name().equals("EVENT")) {
                	String pmFileId = pm.getFileId() != null ? "%3A" + pm.getFileId() : "";
                    fileName =
                        pm.getId() + pmFileId + PREMIS_FILE_TYPE;
                } else {
                    return;
                }
                
                java.io.File file = modelService
                    .getStorage()
                    .getDirectAccess(aipPath)
                    .getPath()
                    .resolve(Path.of(IPConstants.REPRESENTATIONS_FOLDER))
                    .resolve(Path.of(safeRepresentationId))
                    .resolve(Path.of(IPConstants.PRESERVATION_FOLDER))
                    .resolve(subFolders)
                    .resolve(fileName)
                    .toFile();

                if (file.exists()) {
                    String relativeFilePath =
                        IPConstants.METADATA +
                        java.io.File.separator +
                        IPConstants.PRESERVATION +
                        java.io.File.separator +
                        subFolders +
                        java.io.File.separator +
                        file.getName();

                    checkAmdSec(metsWrapper);

                    Optional<MdSecType> fileInMets = metsWrapper
                        .getMets()
                        .getAmdSec()
                        .getFirst()
                        .getDigiprovMD()
                        .stream()
                        .filter(m -> hrefEquals(m, relativeFilePath))
                        .findFirst();
                    if (!fileInMets.isPresent()) {
                        addPremisToMETS(
                            relativeFilePath,
                            file,
                            metsWrapper.getMets(),
                            metsPath,
                            false
                        );
                        
                        AIP aip = modelService.retrieveAIP(pm.getAipId());
                        updateRepresentationInRootMETS(aip, pm.getRepresentationId(), modelService);
                    	updateLastModDateInParentMETS(aip, modelService);
                    }
                }
            }
            
        } catch (
            AuthorizationDeniedException
            | DatatypeConfigurationException
            | GenericException
            | IOException
            | IPException
            | JAXBException
            | NotFoundException
            | RequestNotValidException
            | SAXException e
        ) {
            LOG.error(
                "Then update the original AIP {} METS file - Error: {}",
                pm.getAipId(),
                e
            );
        } finally {
            METS_LOCK.unlock();
        }
    }

    public static void addPremisToIngestedRepresentation(
        String aipId,
        String representationId,
        String representationUUID,
        ModelService modelService) {
    	
        boolean keepOriginalMets = RodaCoreFactory.getProperty(
            RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS,
            false
        );
        if (!keepOriginalMets) {
            return;
        }

        METS_LOCK.lock();
        try {
            StoragePath aipPath = ModelUtils.getAIPStoragePath(aipId);
            Path representationPath = Path.of(
                IPConstants.REPRESENTATIONS_FOLDER
            ).resolve(Path.of(representationId));
            Path metsPath = OriginalMETSUtils.metsPath(
                modelService,
                aipPath,
                representationPath
            );
            MetsWrapper metsWrapper = new MetsWrapper(
                METSUtils.instantiateMETSFromFile(metsPath),
                metsPath
            );

            String fileName =
                REPRESENTATION_FILE_PREFIX +
                representationUUID +
                PREMIS_FILE_TYPE;
            java.io.File file = modelService
                .getStorage()
                .getDirectAccess(aipPath)
                .getPath()
                .resolve(Path.of(IPConstants.REPRESENTATIONS_FOLDER))
                .resolve(Path.of(representationId))
                .resolve(Path.of(IPConstants.PRESERVATION_FOLDER))
                .resolve(fileName)
                .toFile();

            if (file.exists()) {
                String relativeFilePath =
                    IPConstants.METADATA +
                    java.io.File.separator +
                    IPConstants.PRESERVATION +
                    java.io.File.separator +
                    file.getName();

                checkAmdSec(metsWrapper);

                Optional<MdSecType> fileInMets = metsWrapper
                    .getMets()
                    .getAmdSec()
                    .getFirst()
                    .getDigiprovMD()
                    .stream()
                    .filter(m -> hrefEquals(m, relativeFilePath))
                    .findFirst();

                if (fileInMets.isPresent()) {
                	metsWrapper
                    .getMets()
                    .getAmdSec()
                    .getFirst()
                    .getDigiprovMD()
                    .remove(fileInMets.get());
                }
                
                addPremisToMETS(
                    relativeFilePath,
                    file,
                    metsWrapper.getMets(),
                    metsPath,
                    false);
                
                AIP aip = modelService.retrieveAIP(aipId);
                updateRepresentationInRootMETS(aip, representationId, modelService);
            	updateLastModDateInParentMETS(aip, modelService);
                
            }
            
        } catch (
            AuthorizationDeniedException
            | DatatypeConfigurationException
            | GenericException
            | IOException
            | IPException
            | JAXBException
            | NotFoundException
            | RequestNotValidException
            | SAXException e
        ) {
            LOG.error(
                "Then update the original AIP {} representation {} METS file - Error: {}",
                aipId,
                representationId,
                e
            );
        } finally {
            METS_LOCK.unlock();
        }
    }

    /**
     * Updates the Parent link in the child's METS (held in {@code metsWrapper},
     * written by the caller) and the Children links in the old and new parent's
     * METS. The new parent is only updated when its METS exists.
     *
     * @return true if {@code metsWrapper} was changed and needs to be written.
     */
    public static boolean handleParentAIP(
        ModelService modelService,
        String aipId,
        MetsWrapper metsWrapper
    )
        throws
        	AuthorizationDeniedException,
        	DatatypeConfigurationException,
        	GenericException,
        	IOException,
        	IPException,
        	JAXBException,
        	NotFoundException,
        	RequestNotValidException,
        	SAXException
    {
        METS_LOCK.lock();
        try {
            return handleParentAIPLocked(modelService, aipId, metsWrapper);
        } finally {
            METS_LOCK.unlock();
        }
    }

    private static boolean handleParentAIPLocked(
        ModelService modelService,
        String aipId,
        MetsWrapper metsWrapper
    )
        throws
        	AuthorizationDeniedException,
        	DatatypeConfigurationException,
        	GenericException,
        	IOException,
        	IPException,
        	JAXBException,
        	NotFoundException,
        	RequestNotValidException,
        	SAXException
    {
        AIP aip = modelService.retrieveAIP(aipId);
        AIP parentAIP = null;
        boolean changed = false;

        if (aip.getParentId() != null) {
            parentAIP = modelService.retrieveAIP(
                modelService.retrieveAIP(aipId).getParentId()
            );
        }

        DivType divType = getStructMapRelatedPackageDiv(metsWrapper);
        Optional<DivType> optionalAncestorDivType = divType
            .getDiv()
            .stream()
            .filter(d -> ANCESTORS.equals(d.getLABEL()))
            .findFirst();

        if (parentAIP != null) {
            final String pId = parentAIP.getId();
            
            DivType ancestorDivType;
            if (!optionalAncestorDivType.isPresent()) {
                ancestorDivType = createDivType(null, ANCESTORS);
                divType.getDiv().add(ancestorDivType);
            } else {
                ancestorDivType = optionalAncestorDivType.get();
            }

            Optional<DivType.Mptr> optionalDivTypeMptr = ancestorDivType
                .getMptr()
                .stream()
                .filter(m -> pId.equals(m.getHref()))
                .findFirst();

            if (!optionalDivTypeMptr.isPresent()) {
                Optional<DivType.Mptr> optionalOldDivTypeMptr = ancestorDivType
                    .getMptr()
                    .stream()
                    .findFirst();
                if (optionalOldDivTypeMptr.isPresent()) {
                    removeDescendentFromParent(
                        modelService,
                        aipId,
                        optionalOldDivTypeMptr.get().getHref()
                    );
                }

                ancestorDivType.getMptr().clear();

                DivType.Mptr divTypeMptr = createMptrDivType(parentAIP.getId());
                ancestorDivType.getMptr().add(divTypeMptr);
                changed = true;
            }

            // Idempotent: only writes the parent's METS when the Children link is missing
            if (isMETSExists(modelService, parentAIP)) {
                addDescendentToParent(modelService, aipId, parentAIP.getId());
            }

        } else {
            if (optionalAncestorDivType.isPresent()) {
                DivType ancestorDivType = optionalAncestorDivType.get();

                Optional<DivType.Mptr> optionalDivTypeMptr = ancestorDivType
                    .getMptr()
                    .stream()
                    .findFirst();
                if (optionalDivTypeMptr.isPresent()) {
                    removeDescendentFromParent(
                        modelService,
                        aipId,
                        optionalDivTypeMptr.get().getHref()
                    );
                    changed = true;
                }

                ancestorDivType.getMptr().clear();
            }
        }
        return changed;
    }

    public static DivType getStructMapRelatedPackageDiv(MetsWrapper metsWrapper) {
    	StructMapType structMapType = null;

    	for (StructMapType smt : metsWrapper.getMets().getStructMap()) {
    		if (RELATEDPACKAGES.equals(smt.getLABEL())) {
    			structMapType = smt;
    			break;
    		}
    	}

    	DivType relatedPackageDivType = null;
        if (structMapType == null) {
        	structMapType = new StructMapType();
        	structMapType.setID("uuid-" + UUID.randomUUID().toString());
        	structMapType.setLABEL(RELATEDPACKAGES);
        	relatedPackageDivType = new DivType();
            relatedPackageDivType.setID("uuid-" + UUID.randomUUID().toString());
            structMapType.setDiv(relatedPackageDivType);
            migrateLegacyRelatedPackage(metsWrapper, relatedPackageDivType);
            metsWrapper.getMets().getStructMap().add(structMapType);

        } else {
        	if (structMapType.getDiv() == null) {
        		DivType div = new DivType();
        		div.setID("uuid-" + UUID.randomUUID().toString());
        		structMapType.setDiv(div);
        	}
        	relatedPackageDivType = structMapType.getDiv();
        }

        return relatedPackageDivType;
    }

    /**
     * Moves the Parent/Children divs of the older "RelatedPackage" div (stored
     * below a map's package div) into the RELATEDPACKAGES map, so that links are
     * added and removed where they actually are.
     */
    private static void migrateLegacyRelatedPackage(MetsWrapper metsWrapper, DivType relatedPackageDivType) {
    	for (StructMapType smt : metsWrapper.getMets().getStructMap()) {
    		if (smt.getDiv() == null) {
    			continue;
    		}
    		Iterator<DivType> it = smt.getDiv().getDiv().iterator();
    		while (it.hasNext()) {
    			DivType legacyDiv = it.next();
    			if (LEGACY_RELATEDPACKAGE.equals(legacyDiv.getLABEL())) {
    				relatedPackageDivType.getDiv().addAll(legacyDiv.getDiv());
    				it.remove();
    			}
    		}
    	}
    }
    
    public static DivType getStructMapPackageDiv(StructMapType structMapType) {
    	DivType packageDivType = null;
        if (structMapType.getDiv() == null) {
        	packageDivType = new DivType();
            packageDivType.setID("uuid-" + UUID.randomUUID().toString());
            structMapType.setDiv(packageDivType);
            
        } else {
        	packageDivType = structMapType.getDiv();
        }
        
        return packageDivType;
    }

    private static StructMapType getStructMapPackage(MetsWrapper metsWrapper) {
    	StructMapType structMapType = null;
        if (!metsWrapper.getMets().getStructMap().isEmpty()) {
        	for (StructMapType smt : metsWrapper.getMets().getStructMap()) {
        		if (STRUCTMAP_TYPE_PHYSICAL.equals(smt.getTYPE())
        				&& STRUCTMAP_LABEL_CSIP.equals(smt.getLABEL())) {
        			
        			structMapType = smt;
        			break;
        		}
        	}
        }

        if (structMapType == null) {
        	structMapType = new StructMapType();
        	structMapType.setID("uuid-" + UUID.randomUUID().toString());
        	structMapType.setTYPE(STRUCTMAP_TYPE_PHYSICAL);
        	structMapType.setLABEL(STRUCTMAP_LABEL_CSIP); 
            metsWrapper.getMets().getStructMap().add(structMapType);
        }
        
        return structMapType;
    }
    
    private static List<DivType> findDivType(MetsWrapper metsWrapper, String label) {
    	return metsWrapper
                .getMets()
                .getStructMap()
                .getFirst()
                .getDiv()
                .getDiv()
                .stream()
                .filter(s -> Objects.equals(label, s.getLABEL()))
                .toList();
    }

    private static void addDescendentToParent(
        ModelService modelService,
        String aipId,
        String parentAipId
    )
        throws 
        	AuthorizationDeniedException,
        	DatatypeConfigurationException,
        	GenericException, 
        	IOException, 
        	IPException, 
        	JAXBException, 
        	NotFoundException, 
        	RequestNotValidException, 
        	SAXException 
    {
        StoragePath parentAipPath = ModelUtils.getAIPStoragePath(parentAipId);
        Path metsPath = OriginalMETSUtils.metsPath(modelService, parentAipPath);
        MetsWrapper metsWrapper = new MetsWrapper(
            METSUtils.instantiateMETSFromFile(metsPath),
            metsPath
        );

        DivType divType = getStructMapRelatedPackageDiv(metsWrapper);

        Optional<DivType> optionalDescendentsDivType = divType
            .getDiv()
            .stream()
            .filter(f -> DESCENDENTS.equals(f.getLABEL()))
            .findFirst();

        if (!optionalDescendentsDivType.isPresent()) {
            DivType descendentsDivType = createDivType(null, DESCENDENTS);
            divType.getDiv().add(descendentsDivType);
            descendentsDivType.getMptr().add(createMptrDivType(aipId));
            metsWrapper.getMets().getMetsHdr()
    			.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
            writeMETS(metsWrapper.getMets(), metsPath, true);
            updateLastModDateInParentMETS(modelService.retrieveAIP(parentAipId), modelService);

        } else {
            Optional<DivType.Mptr> optionalDivTypeMptr =
                optionalDescendentsDivType
                    .get()
                    .getMptr()
                    .stream()
                    .filter(m -> aipId.equals(m.getHref()))
                    .findFirst();

            if (!optionalDivTypeMptr.isPresent()) {
                optionalDescendentsDivType = divType
                    .getDiv()
                    .stream()
                    .filter(f -> DESCENDENTS.equals(f.getLABEL()))
                    .findFirst();
                optionalDescendentsDivType
                    .get()
                    .getMptr()
                    .add(createMptrDivType(aipId));
                metsWrapper.getMets().getMetsHdr()
        			.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
                writeMETS(metsWrapper.getMets(), metsPath, true);
            	updateLastModDateInParentMETS(modelService.retrieveAIP(parentAipId), modelService);
            }
        }
    }

    private static void removeDescendentFromParent(
        ModelService modelService,
        String aipId,
        String parentAipId
    )
        throws 
        	AuthorizationDeniedException,
        	DatatypeConfigurationException,
        	GenericException, 
        	IOException, 
        	IPException, 
        	JAXBException, 
        	NotFoundException, 
        	RequestNotValidException, 
        	SAXException 
    {
        StoragePath parentAipPath = ModelUtils.getAIPStoragePath(parentAipId);
        Path metsPath = OriginalMETSUtils.metsPath(modelService, parentAipPath);
        if (!Files.exists(metsPath)) {
            LOG.debug("Parent AIP {} has no METS, nothing to remove for child {}", parentAipId, aipId);
            return;
        }
        MetsWrapper metsWrapper = new MetsWrapper(
            METSUtils.instantiateMETSFromFile(metsPath),
            metsPath
        );

        DivType divType = getStructMapRelatedPackageDiv(metsWrapper);
        Optional<DivType> optionalDescendentsDivType = divType
            .getDiv()
            .stream()
            .filter(f -> DESCENDENTS.equals(f.getLABEL()))
            .findFirst();

        if (optionalDescendentsDivType.isPresent()) {
            Optional<DivType.Mptr> optionalDivTypeMptr =
                optionalDescendentsDivType
                    .get()
                    .getMptr()
                    .stream()
                    .filter(m -> aipId.equals(m.getHref()))
                    .findFirst();
            if (optionalDivTypeMptr.isPresent()) {
                optionalDescendentsDivType
                    .get()
                    .getMptr()
                    .remove(optionalDivTypeMptr.get());
                metsWrapper.getMets().getMetsHdr()
    				.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
                writeMETS(metsWrapper.getMets(), metsPath, true);
            	updateLastModDateInParentMETS(modelService.retrieveAIP(parentAipId), modelService);
            }
        }
    }
    
    public static void handleParentWhenRemovedAIP(
        ModelService modelService,
        String removedAipId,
        String parentAipId
    )
        throws 
        	AuthorizationDeniedException, 
        	DatatypeConfigurationException,
        	GenericException, 
        	IOException, 
        	IPException, 
        	JAXBException, 
        	NotFoundException, 
        	RequestNotValidException, 
        	SAXException {
    	
        boolean keepOriginalMets = RodaCoreFactory.getProperty(
            RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS,
            false
        );
        if (!keepOriginalMets) {
            return;
        }

        METS_LOCK.lock();
        try {
            removeDescendentFromParent(modelService, removedAipId, parentAipId);
        } finally {
            METS_LOCK.unlock();
        }
    }

    public static DivType createDivType(String type, String label) {
        DivType dt = new DivType();
        dt.setID("uuid-" + UUID.randomUUID().toString());
        if (type != null) {
        	dt.setTYPE(type);
        }
        dt.setLABEL(label);
        return dt;
    }

    private static DivType.Mptr createMptrDivType(String aipId) {
        DivType.Mptr mptr = new DivType.Mptr();
        mptr.setLOCTYPE("OTHER");
        mptr.setOTHERLOCTYPE("UUID");
        mptr.setType("simple");
        mptr.setHref(aipId);
        mptr.setTitle("UUID-" + aipId);
        return mptr;
    }

    private static void addPremisToMETS(
        String relativeFilePath,
        java.io.File file,
        Mets mets,
        Path metsPath,
        boolean isRoot
    )
        throws 
        	IOException, 
        	DatatypeConfigurationException, 
        	IPException, 
        	JAXBException 
    {
        MdSecType mdSecType = new MdSecType();
        mdSecType.setID("uuid-" + UUID.randomUUID().toString());
        mdSecType.setGROUPID("PREMIS");
        mdSecType.setSTATUS("CURRENT");
        MdSecType.MdRef ref = new MdSecType.MdRef();
        ref.setID("uuid-" + UUID.randomUUID().toString());
        ref.setHref(relativeFilePath);
        ref.setType("simple");
        ref.setMDTYPEVERSION("3.0");

        ref.setCHECKSUM(
            DigestUtils.md5Hex(
                java.nio.file.Files.readAllBytes(file.toPath())
            ).toUpperCase()
        );
        ref.setCHECKSUMTYPE("MD5");

        ref.setSIZE(FileUtils.sizeOf(file));
        ref.setLOCTYPE("URL");
        ref.setMDTYPE("PREMIS");
        ref.setMIMETYPE(XML_MIME);
        ref.setCREATED(OriginalMETSUtils.dateAndTimeFromLong(file.lastModified()));

        mdSecType.setMdRef(ref);

        mets.getAmdSec().getFirst().getDigiprovMD().add(mdSecType);
        mets
            .getMetsHdr()
            .setLASTMODDATE(OriginalMETSUtils.dateAndTimeFromLong(file.lastModified()));

        writeMETS(mets, metsPath, isRoot);
    }

    private static void checkAmdSec(MetsWrapper metsWrapper)
        throws 
        	IOException,
        	IPException, 
        	JAXBException {
    	
        try {
            metsWrapper.getMets().getAmdSec().getFirst();
        } catch (java.util.NoSuchElementException e) {
            AmdSecType amdSec = new AmdSecType();
            amdSec.setID("uuid-" + UUID.randomUUID().toString());
            metsWrapper.getMets().getAmdSec().add(amdSec);
        }
    }
    
    public static FileGrp createFileGrpRepresentation(String representationId) {
    	FileGrp fileGrp = new FileGrp();
        fileGrp.setID("uuid-" + UUID.randomUUID().toString());
        fileGrp.setUSE(REPRESENTATIONS + "/" + representationId + "/data");
        return fileGrp;
    }
    
    public static FileGrp createFileGrpResource(String name) {
    	FileGrp fileGrp = new FileGrp();
        fileGrp.setID("uuid-" + UUID.randomUUID().toString());
        fileGrp.setUSE(name);
        return fileGrp;
    }
    
    public static void createStructMapRepresentationDiv(StructMapType structMapType, String representationId, FileGrp fileGrp) {
    	DivType presentationDivType = new DivType();
    	presentationDivType.setID("uuid-" + UUID.randomUUID().toString());
    	presentationDivType.setLABEL(representationId);
    	structMapType.setDiv(presentationDivType);
    	
    	DivType dataDivType = new DivType();
    	dataDivType.setID("uuid-" + UUID.randomUUID().toString());
    	dataDivType.setLABEL("Data");
    	presentationDivType.getDiv().add(dataDivType);
    	
    	Fptr fptr = new Fptr();
		fptr.setFILEID(fileGrp);
		dataDivType.getFptr().add(fptr);
    }
    
    public static void createStructMapResourceDiv(StructMapType structMapType, String name, FileGrp fileGrp) {
    	DivType divType = new DivType();
    	divType.setID("uuid-" + UUID.randomUUID().toString());
    	divType.setLABEL(name);
    	structMapType.getDiv().getDiv().add(divType);
    	
    	Fptr fptr = new Fptr();
		fptr.setFILEID(fileGrp);
		divType.getFptr().add(fptr);
    }
    
    public static void addRepresentationToMETS(
    	Representation representation, 
    	ModelService modelService
    ) 
    	throws GenericException, 
    		IOException, 
    		DatatypeConfigurationException, 
    		IPException, 
    		JAXBException, 
    		NotFoundException, 
    		RequestNotValidException, 
    		SAXException,
    		AuthorizationDeniedException
    {
    	METS_LOCK.lock();
    	try {
    		addRepresentationToMETSLocked(representation, modelService);
    	} finally {
    		METS_LOCK.unlock();
    	}
    }

    /**
     * Idempotent: when the root METS already references the representation only
     * its checksum and size are refreshed; a partial reference is rebuilt.
     */
    private static void addRepresentationToMETSLocked(
    	Representation representation,
    	ModelService modelService
    )
    	throws GenericException,
    		IOException,
    		DatatypeConfigurationException,
    		IPException,
    		JAXBException,
    		NotFoundException,
    		RequestNotValidException,
    		SAXException,
    		AuthorizationDeniedException
    {
    	AIP aip = modelService.retrieveAIP(representation.getAipId());
    	StoragePath aipPath = ModelUtils.getAIPStoragePath(representation.getAipId());
    	Path metsPath = OriginalMETSUtils.metsPath(
                modelService,
                aipPath
            );
    	if (!Files.exists(metsPath)) {
    		LOG.debug("AIP {} has no root METS, representation {} not referenced", aip.getId(), representation.getId());
    		return;
    	}
        MetsWrapper metsWrapper = new MetsWrapper(
            METSUtils.instantiateMETSFromFile(metsPath),
            metsPath
        );

        String representationLabel = REPRESENTATIONS + "/" + representation.getId();
        DivType packageDivType = getStructMapPackageDiv(getStructMapPackage(metsWrapper));
        DivType existingDiv = packageDivType.getDiv().stream()
        	.filter(d -> representationLabel.equals(d.getLABEL()))
        	.findFirst().orElse(null);

        FileSec fileSec = metsWrapper.getMets().getFileSec();
        if (fileSec == null) {
        	fileSec = new FileSec();
            fileSec.setID("uuid-" + UUID.randomUUID().toString());
            metsWrapper.getMets().setFileSec(fileSec);
        }
        FileGrp existingFileGrp = fileSec.getFileGrp().stream()
        	.filter(fg -> representationLabel.equals(fg.getUSE()))
        	.findFirst().orElse(null);

        if (existingDiv != null && existingFileGrp != null && !existingFileGrp.getFile().isEmpty()) {
        	updateRepresentationInRootMETS(aip, representation.getId(), modelService);
        	return;
        }
        if (existingDiv != null) {
        	packageDivType.getDiv().remove(existingDiv);
        }
        if (existingFileGrp != null) {
        	fileSec.getFileGrp().remove(existingFileGrp);
        }

        DivType representationDivType = new DivType();
        representationDivType.setID("uuid-" + UUID.randomUUID().toString());
        representationDivType.setTYPE(REPRESENTATION);
        representationDivType.setLABEL(representationLabel);
        packageDivType.getDiv().add(representationDivType);

        FileGrp fileGrp = new FileGrp();
        fileGrp.setID("uuid-" + UUID.randomUUID().toString());
        fileGrp.setUSE(REPRESENTATIONS + "/" + representation.getId());
        fileSec.getFileGrp().add(fileGrp);
        
        FLocat flocat = new FLocat();
        flocat.setID("uuid-" + UUID.randomUUID().toString());
        flocat.setType("simple");
        flocat.setHref(REPRESENTATIONS.toLowerCase() + "/" + representation.getId() + "/" + IPConstants.METS_FILE);
        flocat.setLOCTYPE("URL");
        
        java.io.File file = modelService
                .getStorage()
                .getDirectAccess(aipPath)
                .getPath()
                .resolve(Path.of(IPConstants.REPRESENTATIONS_FOLDER))
                .resolve(Path.of(representation.getId()))
                .resolve(IPConstants.METS_FILE)
                .toFile();
        byte[] representationMets = Files.readAllBytes(file.toPath());
        FileType fileType = new FileType();
        fileType.setID("uuid-" + UUID.randomUUID().toString());
        fileType.setMIMETYPE("text/xml");
        fileType.setCREATED(OriginalMETSUtils.currentDateAndTime());
        fileType.setSIZE(Long.valueOf(representationMets.length));
        fileType.setCHECKSUM(DigestUtils.md5Hex(representationMets).toUpperCase());
        fileType.setCHECKSUMTYPE("MD5");
        fileType.getFLocat().add(flocat);
        fileGrp.getFile().add(fileType);
        
        DivType.Mptr mptr = new DivType.Mptr();
		mptr.setLOCTYPE("URL");
		mptr.setType("simple");
		mptr.setHref(REPRESENTATIONS.toLowerCase() + "/" + representation.getId() + "/" + IPConstants.METS_FILE);
		mptr.setTitle(fileGrp.getID());
		representationDivType.getMptr().add(mptr);
      
		metsWrapper.getMets().getMetsHdr()
			.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
    	writeMETS(metsWrapper.getMets(), metsPath, true);
    	if (aip.getParentId() != null) {
    		updateLastModDateInParentMETS(modelService.retrieveAIP(aip.getParentId()), modelService);
    	}
    }
    
    public static void removeRepresentationFromMETS(
    		ModelService modelService, 
    		String aipId, 
    		String representationId) 
    	throws 
        	AuthorizationDeniedException,
        	DatatypeConfigurationException,
        	GenericException, 
        	IOException, 
        	IPException, 
        	JAXBException, 
        	NotFoundException, 
        	RequestNotValidException, 
        	SAXException {
    	
        boolean keepOriginalMets = RodaCoreFactory.getProperty(
                RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS,
                false);
        if (!keepOriginalMets) {
            return;
        }

        METS_LOCK.lock();
        try {
	    	StoragePath aipPath = ModelUtils.getAIPStoragePath(aipId);
	        Path metsPath = OriginalMETSUtils.metsPath(modelService, aipPath);
	        if (!Files.exists(metsPath)) {
	        	LOG.debug("AIP {} has no root METS, nothing to remove for representation {}", aipId, representationId);
	        	return;
	        }
	        MetsWrapper metsWrapper = new MetsWrapper(
	            METSUtils.instantiateMETSFromFile(metsPath),
	            metsPath
	        );

	        String representationLabel = REPRESENTATIONS + "/" + representationId;
	        DivType packageDivType = getStructMapPackageDiv(getStructMapPackage(metsWrapper));
	        packageDivType.getDiv().removeIf(dt -> representationLabel.equals(dt.getLABEL()));

	        FileSec fileSec = metsWrapper.getMets().getFileSec();
	        if (fileSec != null) {
	        	fileSec.getFileGrp().removeIf(fg -> representationLabel.equals(fg.getUSE()));
	        }

	    	AIP aip = modelService.retrieveAIP(aipId);
	    	metsWrapper.getMets().getMetsHdr()
				.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
	    	writeMETS(metsWrapper.getMets(), metsPath, true);
	    	if (aip.getParentId() != null) {
	    		updateLastModDateInParentMETS(modelService.retrieveAIP(aip.getParentId()), modelService);
	    	}
        } finally {
        	METS_LOCK.unlock();
        }
    }

    public static void updateAIPTypeInMETS(AIP aip, ModelService modelService) {
    	
    	boolean keepOriginalMets = RodaCoreFactory.getProperty(
                RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS,
                false);
        if (!keepOriginalMets) {
            return;
        }

    	METS_LOCK.lock();
    	try {
    		StoragePath aipPath = ModelUtils.getAIPStoragePath(aip.getId());
            Path metsPath = OriginalMETSUtils.metsPath(modelService, aipPath);
            MetsWrapper metsWrapper = new MetsWrapper(
                METSUtils.instantiateMETSFromFile(metsPath),
                metsPath
            );
            
            metsWrapper.getMets().setTYPE(aip.getType());
            metsWrapper.getMets().getMetsHdr()
				.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
        	writeMETS(metsWrapper.getMets(), metsPath, true);
        	if (aip.getParentId() != null) {
        		updateLastModDateInParentMETS(modelService.retrieveAIP(aip.getParentId()), modelService);
        	}
    		
		} catch (AuthorizationDeniedException
				| DatatypeConfigurationException
        		| IOException
        		| IPException
        		| JAXBException
        		| GenericException
                | NotFoundException
        		| RequestNotValidException
        		| SAXException e) {
    	
			LOG.error("Then update the AIP-type in AIP {} - Error: ", aip.getId(), e);
		} finally {
			METS_LOCK.unlock();
		}
    	
    }
    
    public static void updateRepresentationTypeInMETS(
    		Representation representation, 
    		ModelService modelService) {
    	
    	boolean keepOriginalMets = RodaCoreFactory.getProperty(
                RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS,
                false);
        if (!keepOriginalMets) {
            return;
        }

    	METS_LOCK.lock();
    	try {
    		Path representationPath = Path.of(
                    IPConstants.REPRESENTATIONS_FOLDER
                ).resolve(Path.of(representation.getId()));
    		StoragePath aipPath = ModelUtils.getAIPStoragePath(representation.getAipId());
    		Path metsPath = OriginalMETSUtils.metsPath(modelService, aipPath, representationPath);
            MetsWrapper metsWrapper = new MetsWrapper(
                METSUtils.instantiateMETSFromFile(metsPath),
                metsPath
            );
            
            metsWrapper.getMets().setTYPE(representation.getType());
            metsWrapper.getMets().setCONTENTINFORMATIONTYPE(representation.getType());
            
            AIP aip = modelService.retrieveAIP(representation.getAipId());
            metsWrapper.getMets().getMetsHdr()
				.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
        	writeMETS(metsWrapper.getMets(), metsPath, false);
        	updateRepresentationInRootMETS(aip, representation.getId(), modelService);
        	updateLastModDateInParentMETS(aip, modelService);
	
		} catch (AuthorizationDeniedException
				| DatatypeConfigurationException
        		| IOException
        		| IPException
        		| JAXBException
        		| GenericException
                | NotFoundException
        		| RequestNotValidException
        		| SAXException e) {
    	
			LOG.error("Then update the Representation-type in {} within AIP {} - Error: ", representation.getId(), representation.getAipId(), e);
		} finally {
			METS_LOCK.unlock();
		}
    	
    }

    public static void addFilesystemObjectToMETS(
    		org.roda.core.data.v2.ip.File file,
    		ModelService modelService) {
    	
        boolean keepOriginalMets = RodaCoreFactory.getProperty(
                RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS,
                false);
        if (!keepOriginalMets) {
            return;
        }
        
    	if (file.isDirectory()) {
    		addFolderToMETS(file, modelService);
    		
    	} else if (!file.isDirectory()) {
    		addFileToMETS(file, modelService);
    	}	
    }
    
    private static void addFolderToMETS(
    		org.roda.core.data.v2.ip.File file,
    		ModelService modelService) {

    	METS_LOCK.lock();
    	try {
	    	AIP aip = modelService.retrieveAIP(file.getAipId());
	    	Optional<Representation> representation = 
	    			aip.getRepresentations()
	    			.stream()
	    			.filter(r -> r.getId().equals(file.getRepresentationId()))
	    			.findFirst();
	    	
	    	if (representation.isPresent()) {
	    		StoragePath aipPath = ModelUtils.getAIPStoragePath(file.getAipId());
	    		Path representationPath = Path.of(
	                    IPConstants.REPRESENTATIONS_FOLDER
	                )
	    			.resolve(Path.of(representation.get().getId()));
	    		
	    		Path metsPath = OriginalMETSUtils.metsPath(modelService, aipPath, representationPath);
	        	MetsWrapper metsWrapper = new MetsWrapper(
	                METSUtils.instantiateMETSFromFile(metsPath),
	                metsPath
	            );
	        	
	        	DivType dataDiv = getStructMapRepresentationDataDiv(metsWrapper, representation.get().getId());
	        	
        		DivType dt = findDivByPath(dataDiv, file.getPath());
        		if (dt != null) {
        			dt.getDiv().add(createDivType(null, file.getId()));
        			
    	        	metsWrapper.getMets().getMetsHdr()
                		.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
    	        	writeMETS(metsWrapper.getMets(), metsPath, false);
    	        	updateRepresentationInRootMETS(aip, representation.get().getId(), modelService);
    	        	updateLastModDateInParentMETS(modelService.retrieveAIP(representation.get().getAipId()), modelService);	
        		}	
	    	}
	    	
		} catch (AuthorizationDeniedException
				| DatatypeConfigurationException
        		| IOException
        		| IPException
        		| JAXBException
        		| GenericException
                | NotFoundException
        		| RequestNotValidException
        		| SAXException e) {
    	
			LOG.error("Then added folder {} to the representation {} METS file within AIP {} - Error: ", file.getId(), file.getRepresentationId(), file.getAipId(), e);
		} finally {
			METS_LOCK.unlock();
		}
    }
    
    private static void addFileToMETS(
    		org.roda.core.data.v2.ip.File file,
    		ModelService modelService) {
    	
    	try {
	    	AIP aip = modelService.retrieveAIP(file.getAipId());
	    	Optional<Representation> representation = 
	    			aip.getRepresentations()
	    			.stream()
	    			.filter(r -> r.getId().equals(file.getRepresentationId()))
	    			.findFirst();
	    	
	    	if (representation.isPresent()) {
	    		StoragePath aipPath = ModelUtils.getAIPStoragePath(file.getAipId());
	    		Path representationPath = Path.of(
	                    IPConstants.REPRESENTATIONS_FOLDER
	                )
	    			.resolve(Path.of(representation.get().getId()));
	    		
	    		Path metsPath = OriginalMETSUtils.metsPath(modelService, aipPath, representationPath);

	        	String fileFullname = "";
	            String mime = "";
	            
	            FileType fileType = new FileType();
	            fileType.setID("uuid-" + UUID.randomUUID().toString());
	            
	            // Not the best solution but necessary
	            // First try with Siegfried, if none result then collect the file properties internally from Java
	        	try {
	        		DirectResourceAccess directAccess = modelService.getDirectAccess(file);
		        	String fileProps = SiegfriedPluginUtils.runSiegfriedOnPath(directAccess.getPath());	
		        	final JsonNode jsonObject = JsonUtils.parseJson(fileProps);
		            final JsonNode files = jsonObject.get("files");
		            
		            fileFullname = jsonObject.get("files").get(0).get("filename").toString().replaceAll("\"", "");
		            fileType.setSIZE(Long.valueOf(
		            		jsonObject.get("files").get(0).get("filesize").toString().replaceAll("\"", "")
		            ));
		            fileType.setCREATED(OriginalMETSUtils.dateAndTimeFromUTC(
		            		jsonObject.get("files").get(0).get("modified").toString().replaceAll("\"", "")
		            ));
		            
		            mime = jsonObject.get("files").get(0).get("matches").get(0).get("mime").toString().replaceAll("\"", "");
		            
	        	} catch (PluginException e) {
	        		LOG.info("Couldn't connect to Siegfied or Siegfried couldn't find file. Then file properties collects internally from Java.");
	        		
	        		Path file2Path = Path.of( file.getPath().stream().map(p -> p).collect(Collectors.joining(java.io.File.separator)) );
	        		
	        		java.io.File file2 = modelService
	                        .getStorage()
	                        .getDirectAccess(aipPath)
	                        .getPath()
	                        .resolve(Path.of(IPConstants.REPRESENTATIONS_FOLDER))
	                        .resolve(Path.of(file.getRepresentationId()))
	                        .resolve("data")
	                        .resolve(file2Path)
	                        .resolve(file.getId())
	                        .toFile();
	        		
	        		if (file2.exists()) {
	        			fileFullname = file2.getAbsolutePath();
	        			
	        			fileType.setSIZE(FileUtils.sizeOf(file2));
	        			fileType.setCREATED(OriginalMETSUtils.dateAndTimeFromLong(file2.lastModified()));
	        		}
	        	}
	        	
	        	FileType.FLocat flocat = new FileType.FLocat();
	            flocat.setID("uuid-" + UUID.randomUUID().toString());
	            flocat.setType("simple");
	            flocat.setHref(HREF_DATA_PREFIX + constructFilepath(file));
	            flocat.setLOCTYPE("URL");
	            
	            String md5Checksum;
	            try (InputStream is = Files.newInputStream(Path.of(fileFullname))) {
	                md5Checksum = DigestUtils.md5Hex(is).toUpperCase();
	            }
	            
	            fileType.setMIMETYPE(mime);
	            fileType.setCHECKSUM(md5Checksum);
	            fileType.setCHECKSUMTYPE("MD5");
	            fileType.getFLocat().add(flocat);
	        	
	            // Siegfried (above) runs outside the lock; only the METS read-modify-write is guarded
	            METS_LOCK.lock();
	            try {
		        	MetsWrapper metsWrapper = new MetsWrapper(
		                METSUtils.instantiateMETSFromFile(metsPath),
		                metsPath
		            );

		            DivType dataDiv = getStructMapRepresentationDataDiv(metsWrapper, file.getRepresentationId());
		            DivType dt = findDivByPath(dataDiv, file.getPath());
	        		if (dt != null) {
	        			FileGrp dataFileGrp = getFileGrp(metsWrapper, REPRESENTATIONS + "/" + file.getRepresentationId() + "/data");
	        			dataFileGrp.getFile().add(fileType);

	        			DivType.Fptr fptr = new DivType.Fptr();
	        			fptr.setFILEID(fileType);
	        			dt.getFptr().add(fptr);

	    	        	metsWrapper.getMets().getMetsHdr()
	                		.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
	    	        	writeMETS(metsWrapper.getMets(), metsPath, false);
	    	        	updateRepresentationInRootMETS(aip, representation.get().getId(), modelService);
	    	        	updateLastModDateInParentMETS(modelService.retrieveAIP(representation.get().getAipId()), modelService);
	        		}
	            } finally {
	            	METS_LOCK.unlock();
	            }
	    	}
	    	
		} catch (AuthorizationDeniedException
        		| DatatypeConfigurationException
        		| IOException
        		| IPException
        		| JAXBException
        		| GenericException
                | NotFoundException
        		| RequestNotValidException
        		| SAXException e) {
    	
			LOG.error("Then added file {} to the representation {} METS file within AIP {} - Error: ", file.getId(), file.getRepresentationId(), file.getAipId(), e);
		}
    }
    
    private static DivType getStructMapRepresentationDataDiv(MetsWrapper metsWrapper, String representationId) {
    	StructMapType structMap = getStructMapPackage(metsWrapper);
    	String dataUse = REPRESENTATIONS + "/" + representationId + "/data";

    	if (structMap.getDiv() == null) {
    		// New or incomplete CSIP map: build root and Data division, reusing an existing data file group
    		createStructMapRepresentationDiv(structMap, representationId, getFileGrp(metsWrapper, dataUse));
    	}

    	DivType rootDiv = structMap.getDiv();
    	if (!representationId.equals(rootDiv.getLABEL())) {
    		return null;
    	}

    	for (DivType dt : rootDiv.getDiv()) {
    		if ("data".equalsIgnoreCase(dt.getLABEL())) {
    			return dt;
    		}
    	}

    	DivType dataDiv = createDivType(null, "Data");
    	Fptr fptr = new Fptr();
    	fptr.setFILEID(getFileGrp(metsWrapper, dataUse));
    	dataDiv.getFptr().add(fptr);
    	rootDiv.getDiv().add(dataDiv);
    	return dataDiv;
    }
    
    private static FileGrp getFileGrp(MetsWrapper metsWrapper, String useLabel){
    	if (metsWrapper.getMets().getFileSec() == null) {
    		ObjectFactory of = new ObjectFactory();
    		FileSec fileSec = of.createMetsTypeFileSec();
    		fileSec.setID("uuid-" + UUID.randomUUID().toString());
    		metsWrapper.getMets().setFileSec(fileSec);
    	}
    	
    	FileSec.FileGrp fileGrp = null;
    	for (FileSec.FileGrp fg : metsWrapper.getMets().getFileSec().getFileGrp()) {
    		if (useLabel.equals(fg.getUSE())) {
    			fileGrp = fg;
    			break;
    		}
    	}
    	
    	if (fileGrp == null) {
    		fileGrp = new FileSec.FileGrp();
    		fileGrp.setID("uuid-" + UUID.randomUUID().toString());
    		fileGrp.setUSE(useLabel);
    		metsWrapper.getMets().getFileSec().getFileGrp().add(fileGrp);
    	}
    	
    	return fileGrp;
    }
    
    private static String constructFilepath(org.roda.core.data.v2.ip.File file) {
    	String filepath = "";
    	if (!file.getPath().isEmpty()) {
    		filepath = file.getPath().stream().collect(Collectors.joining("/"))  + "/";
    	}
    	return filepath + file.getId();
    }
    
    public static void removeFilesystemObjectFromMETS(
    		org.roda.core.data.v2.ip.File file,
    		ModelService modelService) {
    	
        boolean keepOriginalMets = RodaCoreFactory.getProperty(
                RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS,
                false);
        if (!keepOriginalMets) {
            return;
        }

    	METS_LOCK.lock();
    	try {
	    	if (file.isDirectory()) {
	    		removeFolderFromMETS(file, modelService);

	    	} else if (!file.isDirectory()) {
	    		removeFileFromMETS(file, modelService);
	    	}
    	} finally {
    		METS_LOCK.unlock();
    	}
    }

    /** Walks the path from topDiv without modifying the caller's list. */
    private static DivType findDivByPath(DivType topDiv, List<String> path) {
    	return findDivByPath(topDiv, path, false);
    }

    /** As findDivByPath, but creates missing folder divisions. */
    private static DivType findOrCreateDivByPath(DivType topDiv, List<String> path) {
    	return findDivByPath(topDiv, path, true);
    }

    private static DivType findDivByPath(DivType topDiv, List<String> path, boolean create) {
    	DivType current = topDiv;
    	for (String segment : path) {
    		if (current == null) {
    			return null;
    		}
    		DivType next = null;
    		for (DivType divType : current.getDiv()) {
    			if (Objects.equals(segment, divType.getLABEL())) {
    				next = divType;
    				break;
    			}
    		}
    		if (next == null && create) {
    			next = createDivType(null, segment);
    			current.getDiv().add(next);
    		}
    		current = next;
    	}
    	return current;
    }

    /** Collects all descendant divisions of topDiv (depth first, every branch). */
    private static List<DivType> findSubDiv(DivType topDiv, List<DivType> subDivType) {
    	if (topDiv == null) {
    		return subDivType;
    	}

		for (DivType divType : topDiv.getDiv()) {
			subDivType.add(divType);
			findSubDiv(divType, subDivType);
		}

		return subDivType;
    }
    
    private static void removeFolderFromMETS(
    		org.roda.core.data.v2.ip.File file,
    		ModelService modelService) {
    	
    	try {
	    	AIP aip = modelService.retrieveAIP(file.getAipId());
	    	Optional<Representation> representation = 
	    			aip.getRepresentations()
	    			.stream()
	    			.filter(r -> r.getId().equals(file.getRepresentationId()))
	    			.findFirst();
	    	
	    	if (representation.isPresent()) {
	    		StoragePath aipPath = ModelUtils.getAIPStoragePath(file.getAipId());
	    		Path representationPath = Path.of(
	                    IPConstants.REPRESENTATIONS_FOLDER
	                )
	    			.resolve(Path.of(representation.get().getId()));
	    		
	    		Path metsPath = OriginalMETSUtils.metsPath(modelService, aipPath, representationPath);
	        	MetsWrapper metsWrapper = new MetsWrapper(
	                METSUtils.instantiateMETSFromFile(metsPath),
	                metsPath
	            );
	        	
	        	DivType dataDiv = getStructMapRepresentationDataDiv(metsWrapper, representation.get().getId());
	        	DivType parentDiv = findDivByPath(dataDiv, file.getPath());
	        	if (parentDiv != null) {
	        		List<String> path = new ArrayList<String>();
	        		path.add(file.getId());
	        		DivType divTypeToRemove = findDivByPath(parentDiv, path);
		        	if (divTypeToRemove != null) {
		        		
		        		// When removing folders with subfolders we have to cleanup filesec.
		        		FileGrp dataFileGrp = getFileGrp(metsWrapper, REPRESENTATIONS + "/" + file.getRepresentationId() + "/data");
			        	List<FileType> filesToRemove = new ArrayList<>();
			        	
			        	List<DivType> subDivType = new ArrayList<DivType>();
			        	subDivType.add(divTypeToRemove);
			        	for (DivType dt : findSubDiv(divTypeToRemove, subDivType)) {
			        		for (Fptr fptr : dt.getFptr()) {
					        	for (FileType fileType : dataFileGrp.getFile()) {
				    				if (fptr.getFILEID().equals(fileType)) {
				    					filesToRemove.add(fileType);
				    				}
					        	}
				    		}
			        	}
			        	
		        		for (FileType ft : filesToRemove) {
		        			dataFileGrp.getFile().remove(ft);
		        		}
			        	
		        		parentDiv.getDiv().remove(divTypeToRemove);
		        		metsWrapper.getMets().getMetsHdr()
                			.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
		        		writeMETS(metsWrapper.getMets(), metsPath, false);
		        		updateRepresentationInRootMETS(aip, representation.get().getId(), modelService);
		        		updateLastModDateInParentMETS(modelService.retrieveAIP(representation.get().getAipId()), modelService);
		        	}
	        	}
	    	}
	    	
		} catch (AuthorizationDeniedException
				| DatatypeConfigurationException
        		| IOException
        		| IPException
        		| JAXBException
        		| GenericException
                | NotFoundException
        		| RequestNotValidException
        		| SAXException e) {
    	
			LOG.error("Then removed file {} from the representation {} METS file within AIP {} - Error: ", file.getId(), file.getRepresentationId(), file.getAipId(), e);
		}
    }
    
    private static void removeFileFromMETS(
    		org.roda.core.data.v2.ip.File file,
    		ModelService modelService) {
    	
    	try {
	    	AIP aip = modelService.retrieveAIP(file.getAipId());
	    	Optional<Representation> representation = 
	    			aip.getRepresentations()
	    			.stream()
	    			.filter(r -> r.getId().equals(file.getRepresentationId()))
	    			.findFirst();
	    	
	    	if (representation.isPresent()) {
	    		StoragePath aipPath = ModelUtils.getAIPStoragePath(file.getAipId());
	    		Path representationPath = Path.of(
	                    IPConstants.REPRESENTATIONS_FOLDER
	                )
	    			.resolve(Path.of(representation.get().getId()));
	    		
	    		Path metsPath = OriginalMETSUtils.metsPath(modelService, aipPath, representationPath);
	        	MetsWrapper metsWrapper = new MetsWrapper(
	                METSUtils.instantiateMETSFromFile(metsPath),
	                metsPath
	            );
	        	
	        	FileGrp dataFileGrp = getFileGrp(metsWrapper, REPRESENTATIONS + "/" + file.getRepresentationId() + "/data");
	        	String fileHref = HREF_DATA_PREFIX + constructFilepath(file);
	        	List<FileType> filesToRemove = new ArrayList<>();
	        	for (FileType fileType : dataFileGrp.getFile()) {
	    			for (FileType.FLocat flocat : fileType.getFLocat()) {
	    				if (fileHref.equals(flocat.getHref())) {
	    					filesToRemove.add(fileType);
	    				}
	    			}
	        	}

	        	DivType dataDiv = getStructMapRepresentationDataDiv(metsWrapper, file.getRepresentationId());

	        	if (!filesToRemove.isEmpty()) {
	        		for (FileType fileType : filesToRemove) {
	        			dataFileGrp.getFile().remove(fileType);
	        			// A missing division or Fptr is an empty result: the file entry is still removed
	        			DivAndFptr divAndFptr = findDivAndFptrByPathAndFileId(dataDiv, file.getPath(), fileType);
	        			if (divAndFptr != null) {
	        				divAndFptr.getDivType().getFptr().remove(divAndFptr.getFptr());
	        			}
	        		}
	        				
	        		metsWrapper.getMets().getMetsHdr()
                		.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
	        		writeMETS(metsWrapper.getMets(), metsPath, false);
	        		updateRepresentationInRootMETS(aip, representation.get().getId(), modelService);
	        		updateLastModDateInParentMETS(modelService.retrieveAIP(representation.get().getAipId()), modelService);
	        	}
	    	}
	    	
		} catch (AuthorizationDeniedException
				| DatatypeConfigurationException
        		| IOException
        		| IPException
        		| JAXBException
        		| GenericException
                | NotFoundException
        		| RequestNotValidException
        		| SAXException e) {
    	
			LOG.error("Then removed file {} from the representation {} METS file within AIP {} - Error: ", file.getId(), file.getRepresentationId(), file.getAipId(), e);
		}
    }
    
    private static DivAndFptr findDivAndFptrByPathAndFileId(DivType topDiv, List<String> path, FileType fileType) {
    	DivAndFptr divAndFptr = null;
    	DivType divType = findDivByPath(topDiv, path);
    	if (divType == null || fileType == null) {
    		return null;
    	}
		for (Fptr fptr : divType.getFptr()) {
			if (fptr.getFILEID().equals(fileType)) {
				divAndFptr = new DivAndFptr(divType, fptr);
				break;
			}		
		}
	    
		return divAndFptr;
    }

    private static FileType findFileById(MetsWrapper metsWrapper, String id) {
    	FileType file = null;
    	FileGrp dataFileGrp = getFileGrp(metsWrapper, "Data");
    	for (FileType f : dataFileGrp.getFile()) {
			if (file.getID().equals(id)) {
				file = f;
				break;
			}
    	}
    	
    	return file;
    }
    
    public static void moveFilesystemObjectInMETS(
    		org.roda.core.data.v2.ip.File fileToMove,
    		org.roda.core.data.v2.ip.File newFile,
    		ModelService modelService) {

        boolean keepOriginalMets = RodaCoreFactory.getProperty(
                RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS,
                false);
        if (!keepOriginalMets) {
            return;
        }

        METS_LOCK.lock();
        try {
        	moveInMETS(fileToMove, newFile, modelService);

        } catch (AuthorizationDeniedException
				| DatatypeConfigurationException
        		| IOException
        		| IPException
        		| JAXBException
        		| GenericException
                | NotFoundException
        		| RequestNotValidException
        		| SAXException e) {

			LOG.error("Then moved {} in the representation {} METS file within AIP {} - Error: ", fileToMove.getId(), fileToMove.getRepresentationId(), fileToMove.getAipId(), e);
        } finally {
        	METS_LOCK.unlock();
        }
    }

    /** A representation METS.xml read into memory. */
    private record RepresentationMets(AIP aip, String representationId, Path metsPath, MetsWrapper metsWrapper) {
    	DivType dataDiv() {
    		return getStructMapRepresentationDataDiv(metsWrapper, representationId);
    	}

    	FileGrp dataFileGrp() {
    		return getFileGrp(metsWrapper, REPRESENTATIONS + "/" + representationId + "/data");
    	}
    }

    private static RepresentationMets openRepresentationMets(ModelService modelService, String aipId,
    		String representationId)
    	throws AuthorizationDeniedException, GenericException, NotFoundException, RequestNotValidException,
    		IOException, JAXBException, SAXException {

    	AIP aip = modelService.retrieveAIP(aipId);
    	if (aip.getRepresentations().stream().noneMatch(r -> r.getId().equals(representationId))) {
    		return null;
    	}
    	Path metsPath = OriginalMETSUtils.metsPath(modelService, ModelUtils.getAIPStoragePath(aipId),
    		Path.of(IPConstants.REPRESENTATIONS_FOLDER).resolve(representationId));
    	if (!Files.exists(metsPath)) {
    		return null;
    	}
    	return new RepresentationMets(aip, representationId, metsPath,
    		new MetsWrapper(METSUtils.instantiateMETSFromFile(metsPath), metsPath));
    }

    private static void saveRepresentationMets(RepresentationMets rm, ModelService modelService)
    	throws AuthorizationDeniedException, DatatypeConfigurationException, GenericException, IOException,
    		IPException, JAXBException, NotFoundException, RequestNotValidException, SAXException {

    	rm.metsWrapper().getMets().getMetsHdr().setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
    	writeMETS(rm.metsWrapper().getMets(), rm.metsPath(), false);
    	updateRepresentationInRootMETS(rm.aip(), rm.representationId(), modelService);
    	updateLastModDateInParentMETS(rm.aip(), modelService);
    }

    /**
     * Moves a file or folder entry. Within one representation METS.xml is
     * rewritten once; across representations the entry is removed from the
     * source METS.xml, added to the destination METS.xml and both root entries
     * are updated. The target division is found or created before anything is
     * removed; if that is impossible nothing is written.
     */
    private static void moveInMETS(
    		org.roda.core.data.v2.ip.File fileToMove,
    		org.roda.core.data.v2.ip.File newFile,
    		ModelService modelService)
    	throws AuthorizationDeniedException, DatatypeConfigurationException, GenericException, IOException,
    		IPException, JAXBException, NotFoundException, RequestNotValidException, SAXException {

    	RepresentationMets source = openRepresentationMets(modelService, fileToMove.getAipId(),
    		fileToMove.getRepresentationId());
    	if (source == null) {
    		LOG.debug("No METS for representation {} of AIP {}, move of {} not recorded",
    			fileToMove.getRepresentationId(), fileToMove.getAipId(), fileToMove.getId());
    		return;
    	}
    	boolean sameRepresentation = fileToMove.getAipId().equals(newFile.getAipId())
    		&& fileToMove.getRepresentationId().equals(newFile.getRepresentationId());
    	RepresentationMets target = sameRepresentation ? source
    		: openRepresentationMets(modelService, newFile.getAipId(), newFile.getRepresentationId());

    	String oldHref = HREF_DATA_PREFIX + constructFilepath(fileToMove);
    	String newHref = HREF_DATA_PREFIX + constructFilepath(newFile);
    	FileGrp sourceFileGrp = source.dataFileGrp();
    	DivType sourceParentDiv = findDivByPath(source.dataDiv(), fileToMove.getPath());
    	if (sourceParentDiv == null) {
    		return;
    	}

    	if (fileToMove.isDirectory()) {
    		DivType divToMove = sourceParentDiv.getDiv().stream()
    			.filter(d -> fileToMove.getId().equals(d.getLABEL()))
    			.findFirst().orElse(null);
    		if (divToMove == null) {
    			return;
    		}
    		DivType targetParentDiv = resolveTargetDiv(target, newFile);
    		if (targetParentDiv == null) {
    			return;
    		}
    		List<FileType> movedFiles = filesReferencedBy(divToMove, sourceFileGrp);

    		sourceParentDiv.getDiv().remove(divToMove);
    		if (!fileToMove.getId().equals(newFile.getId())) {
    			divToMove.setLABEL(newFile.getId());
    		}
    		targetParentDiv.getDiv().add(divToMove);

    		if (!sameRepresentation) {
    			sourceFileGrp.getFile().removeAll(movedFiles);
    			target.dataFileGrp().getFile().addAll(movedFiles);
    		}
    		renameFlocatByHref(target.metsWrapper(), oldHref, newHref, target.representationId(), true);

    	} else {
    		FileType fileTypeToMove = null;
    		for (FileType fileType : sourceFileGrp.getFile()) {
    			for (FileType.FLocat flocat : fileType.getFLocat()) {
    				if (oldHref.equals(flocat.getHref())) {
    					fileTypeToMove = fileType;
    				}
    			}
    		}
    		DivAndFptr divAndFptr = findDivAndFptrByPathAndFileId(source.dataDiv(), fileToMove.getPath(), fileTypeToMove);
    		if (divAndFptr == null) {
    			return;
    		}
    		DivType targetParentDiv = resolveTargetDiv(target, newFile);
    		if (targetParentDiv == null) {
    			return;
    		}

    		divAndFptr.getDivType().getFptr().remove(divAndFptr.getFptr());
    		targetParentDiv.getFptr().add(divAndFptr.getFptr());

    		if (!sameRepresentation) {
    			sourceFileGrp.getFile().remove(fileTypeToMove);
    			target.dataFileGrp().getFile().add(fileTypeToMove);
    		}
    		renameFlocatByHref(target.metsWrapper(), oldHref, newHref, target.representationId(), false);
    	}

    	saveRepresentationMets(source, modelService);
    	if (!sameRepresentation) {
    		saveRepresentationMets(target, modelService);
    	}
    }

    private static DivType resolveTargetDiv(RepresentationMets target, org.roda.core.data.v2.ip.File newFile) {
    	DivType targetParentDiv = target == null ? null
    		: findOrCreateDivByPath(target.dataDiv(), newFile.getPath());
    	if (targetParentDiv == null) {
    		LOG.warn("METS needs repair: no target division for {} in representation {} of AIP {}; METS not changed",
    			newFile.getId(), newFile.getRepresentationId(), newFile.getAipId());
    	}
    	return targetParentDiv;
    }

    private static List<FileType> filesReferencedBy(DivType div, FileGrp fileGrp) {
    	List<DivType> divs = new ArrayList<>();
    	divs.add(div);
    	findSubDiv(div, divs);
    	List<FileType> files = new ArrayList<>();
    	for (DivType dt : divs) {
    		for (Fptr fptr : dt.getFptr()) {
    			if (fptr.getFILEID() instanceof FileType fileType && fileGrp.getFile().contains(fileType)) {
    				files.add(fileType);
    			}
    		}
    	}
    	return files;
    }

    /**
     * Files: rewrites only an exact href match. Folders: rewrites the
     * {@code oldHref + "/"} prefix and keeps the rest of the path, so siblings
     * such as data/ab/x.txt are untouched when data/a is renamed.
     */
    private static void renameFlocatByHref(MetsWrapper metsWrapper, String oldHref, String newHref,
    		String representationId, boolean isDirectory) {
    	FileGrp dataFileGrp = getFileGrp(metsWrapper, REPRESENTATIONS + "/" + representationId + "/data");
    	String oldPrefix = oldHref + "/";

    	for (FileType f : dataFileGrp.getFile()) {
    		for (FileType.FLocat flocat : f.getFLocat()) {
    			String href = flocat.getHref();
    			if (href == null) {
    				continue;
    			}
    			if (!isDirectory && href.equals(oldHref)) {
    				flocat.setHref(newHref);
    			} else if (isDirectory && href.startsWith(oldPrefix)) {
    				flocat.setHref(newHref + "/" + href.substring(oldPrefix.length()));
    			}
    		}
    	}
    }

    public static void renameFilesystemObjectInMETS(
    		org.roda.core.data.v2.ip.File fileToRename,
    		org.roda.core.data.v2.ip.File newFile,
    		ModelService modelService) {
    	
        boolean keepOriginalMets = RodaCoreFactory.getProperty(
                RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS,
                false);
        if (!keepOriginalMets) {
            return;
        }

    	if (fileToRename.isDirectory()) {
    		METS_LOCK.lock();
    		try {
    			renameFolderInMETS(fileToRename, newFile, modelService);
    		} finally {
    			METS_LOCK.unlock();
    		}
    	}
    }
    
    private static void renameFolderInMETS(
    		org.roda.core.data.v2.ip.File fileToRename,
    		org.roda.core.data.v2.ip.File newFile,
    		ModelService modelService) {
    	
    	try {
	    	AIP aip = modelService.retrieveAIP(fileToRename.getAipId());
	    	Optional<Representation> representation = 
	    			aip.getRepresentations()
	    			.stream()
	    			.filter(r -> r.getId().equals(fileToRename.getRepresentationId()))
	    			.findFirst();
	    	
	    	if (representation.isPresent()) {
	    		StoragePath aipPath = ModelUtils.getAIPStoragePath(fileToRename.getAipId());
	    		Path representationPath = Path.of(
	                    IPConstants.REPRESENTATIONS_FOLDER
	                )
	    			.resolve(Path.of(representation.get().getId()));
	    		
	    		Path metsPath = OriginalMETSUtils.metsPath(modelService, aipPath, representationPath);
	        	MetsWrapper metsWrapper = new MetsWrapper(
	                METSUtils.instantiateMETSFromFile(metsPath),
	                metsPath
	            );
	        	
	        	String oldFilePath = HREF_DATA_PREFIX + constructFilepath(fileToRename);
	        	String newFilePath = HREF_DATA_PREFIX + constructFilepath(newFile);
	        	// Copy: the caller's path list is shared with newFile and must stay unchanged
	        	List<String> folderPath = new ArrayList<>(fileToRename.getPath());
	        	folderPath.add(fileToRename.getId());
	        	DivType dataDiv = getStructMapRepresentationDataDiv(metsWrapper, fileToRename.getRepresentationId());

        		DivType divTypeToRename = findDivByPath(dataDiv, folderPath);
	        	if (divTypeToRename != null) {
	        		divTypeToRename.setLABEL(newFile.getId());

        			renameFlocatByHref(
        					metsWrapper,
        					oldFilePath,
        					newFilePath,
        					representation.get().getId(),
        					true);
	        		
	        		metsWrapper.getMets().getMetsHdr()
                		.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
	        		writeMETS(metsWrapper.getMets(), metsPath, false);
	        		updateRepresentationInRootMETS(aip, representation.get().getId(), modelService);
	        		updateLastModDateInParentMETS(modelService.retrieveAIP(representation.get().getAipId()), modelService);
	        	}
	    	}
	    	
		} catch (AuthorizationDeniedException
				| DatatypeConfigurationException
        		| IOException
        		| IPException
        		| JAXBException
        		| GenericException
                | NotFoundException
        		| RequestNotValidException
        		| SAXException e) {
    	
			LOG.error("Then moved folder {} in the representation {} METS file within AIP {} - Error: ", fileToRename.getId(), fileToRename.getRepresentationId(), fileToRename.getAipId(), e);
		}
    }
    
    private static void updateLastModDateInParentMETS(
    		AIP aip,
    		ModelService modelService)
        throws 
        	AuthorizationDeniedException,
        	DatatypeConfigurationException,
        	GenericException, 
        	IOException, 
        	IPException, 
        	JAXBException, 
        	NotFoundException, 
        	RequestNotValidException, 
        	SAXException {
    	
        if (isMETSExists(modelService, aip)) {
        	StoragePath aipPath = ModelUtils.getAIPStoragePath(aip.getId());
        	Path metsPath = OriginalMETSUtils.metsPath(modelService, aipPath);
        	
        	executeWithLock(metsPath, () -> {
        		try (FileChannel channel = FileChannel.open(metsPath, StandardOpenOption.WRITE);
 			           @SuppressWarnings("unused") FileLock fileLock = channel.lock()) {
        	
		        	MetsWrapper metsWrapper = new MetsWrapper(
		                    METSUtils.instantiateMETSFromFile(metsPath),
		                    metsPath);
		        	
		        	metsWrapper.getMets().getMetsHdr()
		        		.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
		        	
					writeMETS(metsWrapper.getMets(), metsPath, true);
					
        		} catch (Exception e) {
        			throw new GenericException(e.getMessage(), e);
        		}
        	});
        }
    	
    	if (aip.getParentId() != null) {
    		updateLastModDateInParentMETS(modelService.retrieveAIP(aip.getParentId()), modelService);
    	}
    }
    
    static class DivAndFptr{
    	private DivType divType;
		private Fptr fptr;
    	
    	public DivAndFptr(DivType divType, Fptr fptr) {
    		this.divType = divType;
    		this.fptr = fptr;
    	}
    	
    	public DivType getDivType() {
			return divType;
		}

		public Fptr getFptr() {
			return fptr;
		}
    }

    private static void updateRepresentationInRootMETS(
			AIP aip,
			String representationId, 
			ModelService modelService) 
		throws
			AuthorizationDeniedException,
			IOException,
			IPException,
			JAXBException,
			GenericException,
        	NotFoundException,
			RequestNotValidException,
			SAXException {

        validateRepresentationIdPathComponent(representationId);

        if (!isMETSExists(modelService, aip)) {
        	return;
        }
        
		StoragePath aipPath = ModelUtils.getAIPStoragePath(aip.getId());
		Path metsPath = OriginalMETSUtils.metsPath(
                modelService,
                aipPath
        );
		
		executeWithLock(metsPath, () -> {
			try (FileChannel channel = FileChannel.open(metsPath, StandardOpenOption.WRITE);
			           @SuppressWarnings("unused") FileLock fileLock = channel.lock()) {
			
			
		        MetsWrapper metsWrapper = new MetsWrapper(
		            METSUtils.instantiateMETSFromFile(metsPath),
		            metsPath
		        );
		
				java.io.File file = resolveWithinBase(
		            modelService.getStorage().getDirectAccess(aipPath).getPath(),
		            IPConstants.REPRESENTATIONS,
		            representationId,
		            IPConstants.METS_FILE)
		            .toFile();
	
		        if (file.exists() && metsWrapper.getMets().getFileSec() != null) {
		        	for (FileGrp fileGrp : metsWrapper.getMets().getFileSec().getFileGrp()) {
		        		if (fileGrp.getUSE() != null
		        				&& fileGrp.getUSE().equals(REPRESENTATIONS + "/" + representationId)) {
		        			
			    			// Read once so checksum and size describe the same content
			    			byte[] representationMets = Files.readAllBytes(file.toPath());
			    			FileType fileType = fileGrp.getFile().getFirst();
			    			fileType.setCHECKSUM(DigestUtils.md5Hex(representationMets).toUpperCase());
			    			fileType.setCHECKSUMTYPE("MD5");
			    			fileType.setSIZE(Long.valueOf(representationMets.length));
			    			
				    		writeMETS(metsWrapper.getMets(), metsPath, true);
			    			break;
		        		}
		        	}
		        }
		        
			} catch (Exception e) {
    			throw new GenericException(e.getMessage(), e);
    		}
		});
    }
    
    private static void validateRepresentationIdPathComponent(String representationId)
      throws RequestNotValidException {
      if (!OriginalMETSUtils.isValidPathSegment(representationId)) {
        throw new RequestNotValidException("Invalid representation identifier");
      }
    }

    private static boolean isMETSExists(ModelService modelService, AIP aip)
    	throws
    		AuthorizationDeniedException,
    		GenericException,
    		NotFoundException,
    		RequestNotValidException {
    	
        StoragePath parentAipPath = ModelUtils.getAIPStoragePath(aip.getId());
        java.io.File file = modelService
                .getStorage()
                .getDirectAccess(parentAipPath)
                .getPath()
                .resolve(IPConstants.METS_FILE)
                .toFile();
        if (file.exists()) {
        	return true;
        
        } else {
        	return false;
        }
    }
	
	private static <E extends Exception> void executeWithLock(Path metsPath, ThrowingRunnable<E> action) throws E {
		METS_LOCK.lock();
		try {
			action.run();

		} finally {
			METS_LOCK.unlock();
		}
	}

	private static Path resolveWithinBase(Path base, String... segments) throws RequestNotValidException {
		Path normalizedBase = base.toAbsolutePath().normalize();
		Path target = normalizedBase;
		for (String segment : segments) {
			target = target.resolve(segment);
		}
		target = target.normalize();
		if (!target.startsWith(normalizedBase)) {
			throw new RequestNotValidException("Resolved path is outside the AIP directory");
		}
		return target;
	}

	public static void addDescriptiveMetadataToMETS(DescriptiveMetadata descriptiveMetadata, ModelService modelService) {
		boolean keepOriginalMets = RodaCoreFactory.getProperty(RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS, false);
		if (!keepOriginalMets) {
			return;
		}

		METS_LOCK.lock();
		try {
			String metadataId = descriptiveMetadata.getId();
			String representationId = descriptiveMetadata.getRepresentationId();
			if (!OriginalMETSUtils.isValidPathSegment(metadataId)) {
				LOG.warn("Invalid descriptive metadata id '{}', skipping METS update for AIP {}", metadataId,
					descriptiveMetadata.getAipId());
				return;
			}
			if (representationId != null && !OriginalMETSUtils.isValidPathSegment(representationId)) {
				LOG.warn("Invalid representation id '{}', skipping METS update for AIP {}",
					representationId, descriptiveMetadata.getAipId());
				return;
			}

			StoragePath aipPath = ModelUtils.getAIPStoragePath(descriptiveMetadata.getAipId());
			Path metsPath;
			java.io.File file = null;
			boolean isRoot = true;
			
			if (!isMETSExists(modelService, modelService.retrieveAIP(descriptiveMetadata.getAipId()))) {
				LOG.debug("Then added metadata description {} to the AIP {} - METS don't exists yet.", descriptiveMetadata.getId(), descriptiveMetadata.getAipId());
				return;
			}
			
			if (representationId == null) {
	            metsPath = OriginalMETSUtils.metsPath(
	                modelService,
	                aipPath);

	            file = resolveWithinBase(
	                    modelService.getStorage().getDirectAccess(aipPath).getPath(),
	                    IPConstants.DESCRIPTIVE_FOLDER,
	                    metadataId)
	                    .toFile();

			} else {
				Path representationPath = Path.of(
	                    IPConstants.REPRESENTATIONS_FOLDER
	                ).resolve(Path.of(representationId));

	            metsPath = OriginalMETSUtils.metsPath(
	                modelService,
	                aipPath,
	                representationPath);

	            file = resolveWithinBase(
	                    modelService.getStorage().getDirectAccess(aipPath).getPath(),
	                    IPConstants.REPRESENTATIONS_FOLDER,
	                    representationId,
	                    IPConstants.DESCRIPTIVE_FOLDER,
	                    metadataId)
	                    .toFile();
	            
	            isRoot = false;
			}
			
			if (file != null && file.exists()) {
				MetsWrapper metsWrapper = new MetsWrapper(
		                METSUtils.instantiateMETSFromFile(metsPath),
		                metsPath);
		           
				MdSecType mdSecType = new MdSecType();
				mdSecType.setID("uuid-" + UUID.randomUUID().toString());
				mdSecType.setCREATED(OriginalMETSUtils.currentDateAndTime());
				//mdSecType.setSTATUS("");
				
				String relativeFilePath =
						IPConstants.DESCRIPTIVE_FOLDER +
                        file.getName();
				
		        String md5Checksum;
		        try (InputStream is = Files.newInputStream(file.toPath())) {
		            md5Checksum = DigestUtils.md5Hex(is).toUpperCase();
		        }
				
				MdRef mdRef = new MdRef();
				// Storage ids are not necessarily valid or unique XML IDs; removal matches on href
				mdRef.setID("uuid-" + UUID.randomUUID().toString());
				mdRef.setLOCTYPE("URL");
				mdRef.setType("simple");
				mdRef.setMDTYPEVERSION(descriptiveMetadata.getVersion());
				mdRef.setMDTYPE(descriptiveMetadata.getType().toUpperCase());
				mdRef.setHref(relativeFilePath);
				mdRef.setMIMETYPE(XML_MIME);
				mdRef.setSIZE(Long.valueOf(FileUtils.sizeOf(file)));
				mdRef.setCREATED(OriginalMETSUtils.dateAndTimeFromLong(file.lastModified()));
				mdRef.setCHECKSUM(md5Checksum);
				mdRef.setCHECKSUMTYPE("MD5");
				
				mdSecType.setMdRef(mdRef);
				
		        metsWrapper.getMets().getDmdSec().add(mdSecType);

		        metsWrapper.getMets().getMetsHdr()
        			.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
		        // Write R/METS.xml first, then refresh its root entry and propagate the timestamp
		        writeMETS(metsWrapper.getMets(), metsPath, isRoot);
		        if (!isRoot) {
		        	AIP aip = modelService.retrieveAIP(descriptiveMetadata.getAipId());
		        	updateRepresentationInRootMETS(aip, representationId, modelService);
		        	updateLastModDateInParentMETS(aip, modelService);
		        }
			}

		} catch (AuthorizationDeniedException
				| DatatypeConfigurationException
				| IOException
				| IPException
				| JAXBException
				| GenericException
		    	| NotFoundException
				| RequestNotValidException
				| SAXException e) {
			
			LOG.error("Then added metadata description {} to the AIP {} - Error: ", descriptiveMetadata.getId(), descriptiveMetadata.getAipId(), e);
		} finally {
			METS_LOCK.unlock();
		}

	}
	
	public static void removeDescriptiveMetadataFromMETS(DescriptiveMetadata descriptiveMetadata, ModelService modelService) {
		boolean keepOriginalMets = RodaCoreFactory.getProperty(RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS, false);
		if (!keepOriginalMets) {
			return;
		}

		METS_LOCK.lock();
		try {
			String representationId = descriptiveMetadata.getRepresentationId();
			if (representationId != null && !OriginalMETSUtils.isValidPathSegment(representationId)) {
				LOG.warn("Invalid representation id '{}', skipping METS update for AIP {}",
					representationId, descriptiveMetadata.getAipId());
				return;
			}

			StoragePath aipPath = ModelUtils.getAIPStoragePath(descriptiveMetadata.getAipId());
			Path metsPath;
			boolean isRoot = true;

			if (representationId == null) {
	            metsPath = OriginalMETSUtils.metsPath(
	                modelService,
	                aipPath);

			} else {
				Path representationPath = Path.of(
	                    IPConstants.REPRESENTATIONS_FOLDER
	                ).resolve(Path.of(representationId));
	
	            metsPath = OriginalMETSUtils.metsPath(
	                modelService,
	                aipPath,
	                representationPath);  
	            
	            isRoot = false;
			}
			
			if (!Files.exists(metsPath)) {
				LOG.debug("No METS for AIP {}, nothing to remove for metadata description {}",
					descriptiveMetadata.getAipId(), descriptiveMetadata.getId());
				return;
			}
			MetsWrapper metsWrapper = new MetsWrapper(
	                METSUtils.instantiateMETSFromFile(metsPath),
	                metsPath);

			// Identify the reference by the normalised href of the metadata file, not by XML ID
			String metadataHref = normalizeHref(IPConstants.DESCRIPTIVE_FOLDER + descriptiveMetadata.getId());
			MdSecType mdSecType = null;
			for (MdSecType mst : metsWrapper.getMets().getDmdSec()) {
				if (mst.getMdRef() != null && metadataHref.equals(normalizeHref(mst.getMdRef().getHref()))) {
					mdSecType = mst;
				}
			}

			if (mdSecType != null) {
				metsWrapper.getMets().getDmdSec().remove(mdSecType);

				metsWrapper.getMets().getMetsHdr()
    				.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());
				// Write R/METS.xml first, then refresh its root entry and propagate the timestamp
				writeMETS(metsWrapper.getMets(), metsPath, isRoot);
		        if (!isRoot) {
		        	AIP aip = modelService.retrieveAIP(descriptiveMetadata.getAipId());
		        	updateRepresentationInRootMETS(aip, representationId, modelService);
		        	updateLastModDateInParentMETS(aip, modelService);
		        }
			}

		} catch (AuthorizationDeniedException
				| DatatypeConfigurationException
				| IOException
				| IPException
				| JAXBException
				| GenericException
		    	| NotFoundException
				| RequestNotValidException
				| SAXException e) {
			
			LOG.error("Then removed metadata description {} from the AIP {} - Error: ", descriptiveMetadata.getId(), descriptiveMetadata.getAipId(), e);
		} finally {
			METS_LOCK.unlock();
		}
	}

	private static String normalizeHref(String href) {
		if (href == null) {
			return "";
		}
		return Paths.get(href.replace('\\', '/')).normalize().toString().replace('\\', '/');
	}
}
