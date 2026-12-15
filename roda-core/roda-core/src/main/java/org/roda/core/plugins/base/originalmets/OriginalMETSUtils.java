/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.core.plugins.base.originalmets;

import java.nio.file.Path;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.GregorianCalendar;

import javax.xml.datatype.DatatypeConfigurationException;
import javax.xml.datatype.DatatypeFactory;
import javax.xml.datatype.XMLGregorianCalendar;

import org.joda.time.LocalDateTime;

import org.roda.core.data.exceptions.AuthorizationDeniedException;
import org.roda.core.data.exceptions.GenericException;
import org.roda.core.data.exceptions.NotFoundException;
import org.roda.core.data.exceptions.RequestNotValidException;

import org.roda.core.data.v2.ip.StoragePath;
import org.roda.core.model.ModelService;
import org.roda_project.commons_ip2.model.IPConstants;

/**
 * @author Paul Hedberg <paul.hedberg@skane.se>
 */
public class OriginalMETSUtils {

	public static Path metsPath(ModelService modelService, StoragePath aipPath)
			throws AuthorizationDeniedException, GenericException, NotFoundException, RequestNotValidException {

		Path metsPath = modelService.getStorage().getDirectAccess(aipPath).getPath().resolve(Path.of(IPConstants.METS_FILE));
		return metsPath;
	}

	public static Path metsPath(ModelService modelService, StoragePath aipPath, Path representationPath)
			throws AuthorizationDeniedException, GenericException, NotFoundException, RequestNotValidException {

		if (representationPath.getNameCount() != 2
			|| !isValidPathSegment(representationPath.getFileName().toString())) {
			throw new RequestNotValidException("Invalid representation path: " + representationPath);
		}

		Path metsPath = modelService.getStorage().getDirectAccess(aipPath).getPath().resolve(representationPath).resolve(Path.of(IPConstants.METS_FILE));
		return metsPath;
	}

	/**
	 * Shared identifier rule for METS paths: the value must be exactly one
	 * relative path component (no separators, not "." or "..").
	 */
	public static boolean isValidPathSegment(String value) {
		if (value == null || value.isBlank()) {
			return false;
		}
		if (value.contains("/") || value.contains("\\") || ".".equals(value) || "..".equals(value)) {
			return false;
		}
		Path normalized = Path.of(value).normalize();
		return !normalized.isAbsolute() && normalized.getNameCount() == 1 && normalized.toString().equals(value);
	}

	public static XMLGregorianCalendar currentDateAndTime() throws DatatypeConfigurationException {
		 return DatatypeFactory.newInstance().newXMLGregorianCalendar(LocalDateTime.now().toString());
	}
	
	public static XMLGregorianCalendar dateAndTimeFromUTC(String utc) 
			throws 
				DatatypeConfigurationException,
				DateTimeParseException {
		
		OffsetDateTime odt = OffsetDateTime.parse(utc);
		
		GregorianCalendar gc = GregorianCalendar.from(odt.toZonedDateTime());
		
		return DatatypeFactory.newInstance()
                .newXMLGregorianCalendar(gc);
	}
	
	public static XMLGregorianCalendar dateAndTimeFromLong(Long timestamp) 
			throws 
				DatatypeConfigurationException,
				DateTimeParseException {
		
		GregorianCalendar gc = new GregorianCalendar();
		gc.setTimeInMillis(timestamp);
		
		return DatatypeFactory.newInstance()
				.newXMLGregorianCalendar(gc);
		
	}
}
