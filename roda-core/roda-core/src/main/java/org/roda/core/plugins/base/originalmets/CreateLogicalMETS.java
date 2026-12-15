/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.core.plugins.base.originalmets;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import javax.xml.datatype.DatatypeConfigurationException;
import javax.xml.datatype.DatatypeFactory;

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.FileUtils;
import org.joda.time.LocalDateTime;
import org.roda.core.data.common.RodaConstants;
import org.roda.core.data.exceptions.AlreadyExistsException;
import org.roda.core.data.exceptions.AuthorizationDeniedException;
import org.roda.core.data.exceptions.GenericException;
import org.roda.core.data.exceptions.NotFoundException;
import org.roda.core.data.exceptions.RequestNotValidException;
import org.roda.core.data.utils.JsonUtils;
import org.roda.core.data.utils.XMLUtils;
import org.roda.core.data.v2.ip.AIP;
import org.roda.core.data.v2.ip.File;
import org.roda.core.data.v2.ip.StoragePath;
import org.roda.core.data.v2.ip.metadata.PreservationMetadata;
import org.roda.core.model.ModelService;
import org.roda.core.model.utils.ModelUtils;
import org.roda.core.RodaCoreFactory;
import org.roda.core.storage.ContentPayload;
import org.roda.core.storage.DefaultStoragePath;
import org.roda.core.storage.StorageService;
import org.roda.core.storage.StringContentPayload;
import org.roda.core.storage.fs.FSPathContentPayload;
import org.roda_project.commons_ip2.validator.utils.CHECKSUMTYPE;
import org.roda_project.commons_ip2.mets_v1_12.beans.Mets;
import org.roda_project.commons_ip2.mets_v1_12.beans.StructMapType;
import org.roda_project.commons_ip.utils.IPException;
import org.roda_project.commons_ip2.mets_v1_12.beans.AmdSecType;
import org.roda_project.commons_ip2.mets_v1_12.beans.DivType;
import org.roda_project.commons_ip2.mets_v1_12.beans.MdSecType;
import org.roda_project.commons_ip2.mets_v1_12.beans.MetsType;
import org.roda_project.commons_ip2.mets_v1_12.beans.MetsType.FileSec;
import org.roda_project.commons_ip2.mets_v1_12.beans.MetsType.FileSec.FileGrp;
import org.roda_project.commons_ip2.mets_v1_12.beans.MetsType.MetsHdr.Agent;
import org.roda_project.commons_ip2.mets_v1_12.beans.MetsType.MetsHdr.Agent.Note;
import org.roda_project.commons_ip2.mets_v1_12.beans.ObjectFactory;
import org.roda_project.commons_ip2.model.IPConstants;
import org.roda_project.commons_ip2.model.MetsWrapper;
import org.roda_project.commons_ip2.utils.METSUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.jsonwebtoken.lang.Arrays;
import jakarta.xml.bind.JAXBException;
import org.xml.sax.SAXException;

/**
 * Creates the METS file in the logical AIP
 *
 * @author Paul Hedberg <paul.hedberg@skane.se>
 */
public class CreateLogicalMETS {
	private static final Logger LOG = LoggerFactory.getLogger(CreateLogicalMETS.class);

	private static final String PROFILE = "https://earkaip.dilcis.eu/profile/E-ARK-AIP-v2-2-0.xml";

	public static void create(AIP aip, ModelService modelService) {

		boolean keepOriginalMets = RodaCoreFactory.getProperty(RodaConstants.CORE_PLUGINS_BASE_KEEP_ORIGINAL_METS, false);
		if (!keepOriginalMets) {
			return;
		}

		String softwareVersion = RodaCoreFactory.getProperty("core.plugins.base.keep_original_mets.software_version", "NOT DEFINED");

		UpdateOriginalMETS.METS_LOCK.lock();
		try {
			StoragePath aipPath = ModelUtils.getAIPStoragePath(aip.getId());
			StoragePath metsPath = DefaultStoragePath.parse(aipPath, IPConstants.METS_FILE);

			// Check if METS already exists
			java.io.File file = modelService
                    .getStorage()
                    .getDirectAccess(aipPath)
                    .getPath()
                    .resolve(Path.of(IPConstants.METS_FILE))
                    .toFile();
			if (file.exists()) {
				// Re-run: keep the existing METS, only complete missing parent/child links
				handleParentAIP(aip, aipPath, modelService);
				return;
			}

			ObjectFactory of = new ObjectFactory();
			Mets mets = of.createMets();
			mets.setOBJID(aip.getId());
			mets.setPROFILE(PROFILE);
			mets.setTYPE("MIXED");
			mets.setOTHERTYPE("MIXED");
			mets.setCONTENTINFORMATIONTYPE("MIXED");

			MetsType.MetsHdr metsHeader = new MetsType.MetsHdr();
			metsHeader.setRECORDSTATUS("NEW");
			metsHeader.setCREATEDATE(OriginalMETSUtils.currentDateAndTime());
			metsHeader.setLASTMODDATE(OriginalMETSUtils.currentDateAndTime());

			Agent agent = new Agent();
			agent.setID("uuid-" + UUID.randomUUID().toString());
			agent.setROLE("CREATOR");
			agent.setTYPE("OTHER");
			agent.setOTHERTYPE("SOFTWARE");
			agent.setName("ETERNA");
			Note note = new Note();
			note.setNOTETYPE("SOFTWARE VERSION");
			note.setValue(softwareVersion);
			agent.getNote().add(note);
			metsHeader.getAgent().add(agent);

			metsHeader.setOAISPACKAGETYPE("AIP");
			mets.setMetsHdr(metsHeader);

			AmdSecType amdSec = new AmdSecType();
			amdSec.setID("uuid-" + UUID.randomUUID().toString());
			mets.getAmdSec().add(amdSec);
			
			FileSec fileSec = new FileSec();
			mets.setFileSec(fileSec);
			FileGrp metadataFileGrp = UpdateOriginalMETS.createFileGrpResource(aip.getId() + "/metadata");
			fileSec.getFileGrp().add(metadataFileGrp);
			
			StructMapType structMapType = new StructMapType();
			structMapType.setID("uuid-" + UUID.randomUUID().toString());
	    	structMapType.setTYPE(UpdateOriginalMETS.getStructmapTypePhysical());
	    	structMapType.setLABEL(UpdateOriginalMETS.getStructmapLabelCsip());
	    	structMapType.setDiv(UpdateOriginalMETS.getStructMapPackageDiv(structMapType));
	    	structMapType.getDiv().setLABEL(aip.getId());
	    	UpdateOriginalMETS.createStructMapResourceDiv(structMapType, "Metadata", metadataFileGrp);
			mets.getStructMap().add(structMapType);
	    	
			modelService.getStorage().createBinary(metsPath, new StringContentPayload(XMLUtils.getXMLFromObject(mets)), false);
			handleParentAIP(aip, aipPath, modelService);

		} catch (AlreadyExistsException
        		| AuthorizationDeniedException
        		| DatatypeConfigurationException
        		| GenericException
        		| IOException
            	| IPException
            	| JAXBException
        		| NotFoundException
        		| RequestNotValidException 
        		| SAXException e) {

	    	LOG.error("Then create the logical METS file {} - Error: ", aip.getId(), e);
		} finally {
			UpdateOriginalMETS.METS_LOCK.unlock();
		}
	}
	
	private static void handleParentAIP(AIP aip, StoragePath aipPath, ModelService modelService) 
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
		if (aip.getParentId() != null) {
			Path metsPath = OriginalMETSUtils.metsPath(
                modelService,
                aipPath
            );
            MetsWrapper metsWrapper = new MetsWrapper(
                METSUtils.instantiateMETSFromFile(metsPath),
                metsPath
            );
                    
			if (UpdateOriginalMETS.handleParentAIP(modelService, aip.getId(), metsWrapper)) {
				// This is the AIP's own root METS
				UpdateOriginalMETS.writeMETS(metsWrapper.getMets(), metsPath, true);
			}
		}		
	}
}
