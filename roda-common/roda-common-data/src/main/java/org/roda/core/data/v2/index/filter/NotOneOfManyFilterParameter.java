/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.core.data.v2.index.filter;

import java.io.Serial;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonTypeName;

/**
 * Matchar poster där attributet inte har något av värdena. Översätts till en
 * Solr terms-fråga, som till skillnad från en kedja av NOT-villkor inte räknas
 * mot gränsen för boolean clauses; filtret klarar därför tusentals värden, t.ex.
 * för att utesluta ättlingar till alla noder som redan visas i ett träd.
 * Värdena får bara innehålla bokstäver, siffror och {@code _.:-}.
 */
@JsonTypeName("NotOneOfManyFilterParameter")
public class NotOneOfManyFilterParameter extends FilterParameter {
  @Serial
  private static final long serialVersionUID = 4216405913378823415L;

  private List<String> values = null;

  /**
   * Constructs an empty {@link NotOneOfManyFilterParameter}.
   */
  public NotOneOfManyFilterParameter() {
    // do nothing
  }

  /**
   * Constructs a {@link NotOneOfManyFilterParameter} cloning an existing one.
   *
   * @param other
   *          the {@link NotOneOfManyFilterParameter} to clone.
   */
  public NotOneOfManyFilterParameter(NotOneOfManyFilterParameter other) {
    this(other.getName(), other.getValues());
  }

  /**
   * Constructs a {@link NotOneOfManyFilterParameter} from a list of values.
   *
   * @param name
   *          the name of the attribute.
   * @param values
   *          the values to exclude; copied.
   */
  public NotOneOfManyFilterParameter(String name, List<String> values) {
    setName(name);
    setValues(values);
  }

  @Override
  public String toString() {
    return "NotOneOfManyFilterParameter(name=" + getName() + ", values=" + getValues() + ")";
  }

  @Override
  public int hashCode() {
    final int prime = 31;
    int result = super.hashCode();
    result = prime * result + ((values == null) ? 0 : values.hashCode());
    return result;
  }

  @Override
  public boolean equals(Object obj) {
    if (this == obj) {
      return true;
    }
    if (!super.equals(obj)) {
      return false;
    }
    if (!(obj instanceof NotOneOfManyFilterParameter)) {
      return false;
    }
    NotOneOfManyFilterParameter other = (NotOneOfManyFilterParameter) obj;
    if (values == null) {
      return other.values == null;
    }
    return values.equals(other.values);
  }

  /**
   * @return a copy of the values to exclude, or {@code null} if not set.
   */
  public List<String> getValues() {
    return values == null ? null : new ArrayList<>(values);
  }

  /**
   * @param values
   *          the values to exclude; copied, {@code null} clears them.
   */
  public void setValues(List<String> values) {
    this.values = values == null ? null : new ArrayList<>(values);
  }
}
