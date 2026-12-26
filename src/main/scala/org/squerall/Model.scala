package org.squerall

/** Function that the mappings apply to the objects of a predicate, or to the subjects if there is no predicate */
case class MappedFunction(predicate: Option[String], transformation: String)

/**
 * Data source relevant to a star.
 *
 * @param attributes  attribute that each predicate of the star is mapped to
 * @param idAttribute attribute that the subjects are made of
 */
case class DataSource(path: String,
                      sourceType: String,
                      idAttribute: String,
                      attributes: Seq[(String, String)],
                      functions: Seq[MappedFunction],
                      options: Map[String, String],
                      entity: String)
