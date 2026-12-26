package org.squerall

/** Computes queries over data sets of type T */
trait QueryExecutor[T] {

  /** Whatever has to be done once before a query, which is not a part of its execution time */
  def prepare(): Unit

  /** Collects the data of one star */
  def query(star: StarQuery): T

  /** Joins the data of several stars */
  def join(joins: Seq[Join], dataByStar: Map[String, T]): T

  def project(data: T, columns: Seq[String], distinct: Boolean): T

  def orderBy(data: T, columns: Seq[SortColumn]): T

  def groupBy(data: T, groupBy: GroupBy): T

  def limit(data: T, size: Int): T

  /** Executes the query, only once, until its last result */
  def run(data: T): Results
}
