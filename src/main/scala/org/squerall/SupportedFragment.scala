package org.squerall

import org.apache.jena.graph.{Node, Triple}
import org.apache.jena.query.Query
import org.apache.jena.sparql.core.Var
import org.apache.jena.sparql.expr._
import org.apache.jena.sparql.expr.aggregate.Aggregator
import org.apache.jena.sparql.syntax._
import org.apache.jena.vocabulary.RDF

import scala.collection.JavaConverters._

/**
 * The fragment of SPARQL that Squerall answers. Whatever is out of it is rejected, as ignoring a part of the query
 * would silently return wrong results.
 */
object SupportedFragment {

  private val Comparisons = Set("=", "!=", "<", "<=", ">", ">=")
  private val Aggregations = Set("sum", "min", "max", "avg", "count")
  private val RdfTypeNode: Node = RDF.Nodes.`type`

  def unsupported(what: String): Nothing = throw new SquerallException(s"Query not supported: $what")

  def check(query: Query): Unit = {
    checkClauses(query)

    val elements = query.getQueryPattern match {
      case group: ElementGroup => group.getElements.asScala
      case element => Seq(element)
    }
    val triples = elements.flatMap(triplesOf).distinct
    checkTriples(triples)

    val filtered = elements.collect { case element: ElementFilter => variablesOf(element.getExpr) }.flatten
    checkVariables(query, triples, filtered)
  }

  private def checkClauses(query: Query): Unit = {
    if (!query.isSelectType) unsupported("only SELECT queries are")
    if (query.hasDatasetDescription) unsupported("FROM")
    if (query.hasOffset) unsupported("OFFSET")
    if (query.hasValues) unsupported("VALUES")
    if (query.hasGroupBy && !query.getGroupBy.getExprs.isEmpty) unsupported("GROUP BY an expression, only variables")

    query.getProject.getExprs.asScala.foreach {
      case (_, _: ExprAggregator) =>
      case (name, expression) => unsupported(s"the expression $expression selected as $name")
    }
    if (query.hasAggregators && query.getGroupBy.isEmpty) unsupported("aggregation without GROUP BY")
    if (query.hasGroupBy && query.getAggregators.isEmpty) unsupported("GROUP BY without aggregation, use DISTINCT instead")
    query.getAggregators.asScala.map(_.getAggregator).foreach(aggregator => {
      val isSupported = partsOf(aggregator) match {
        case Array(function, variable) => Aggregations(function) && variable.startsWith("?")
        case _ => false
      }
      if (!isSupported) unsupported(s"the aggregation $aggregator, only SUM, MIN, MAX, AVG and COUNT of a variable")
    })
  }

  /** Function and variable. Jena prints them as e.g. (sum ?price), and does not give access to all of them */
  private[squerall] def partsOf(aggregator: Aggregator): Array[String] =
    aggregator.toPrefixString.stripPrefix("(").stripSuffix(")").split(" ")

  private def triplesOf(element: Element): Seq[Triple] = element match {
    case block: ElementPathBlock => block.getPattern.asScala.toSeq.map(path =>
      if (path.isTriple) path.asTriple else unsupported(s"the property path $path"))
    case block: ElementTriplesBlock => block.getPattern.asScala.toSeq
    case _: ElementFilter => Nil
    case _: ElementOptional => unsupported("OPTIONAL")
    case _: ElementUnion => unsupported("UNION")
    case _: ElementMinus => unsupported("MINUS")
    case _: ElementBind => unsupported("BIND")
    case _: ElementData => unsupported("VALUES")
    case _: ElementSubQuery => unsupported("sub-queries")
    case _: ElementNamedGraph => unsupported("GRAPH")
    case _: ElementService => unsupported("SERVICE")
    case other => unsupported(s"the nested pattern $other")
  }

  private def checkTriples(triples: Seq[Triple]): Unit = {
    if (triples.isEmpty) unsupported("a query without triple patterns")

    triples.foreach(triple => {
      val (subject, predicate, obj) = (triple.getSubject, triple.getPredicate, triple.getObject)

      if (Seq(subject, obj).exists(Var.isBlankNodeVar)) unsupported(s"blank nodes, use variables instead")
      if (!subject.isVariable && !subject.isURI) unsupported(s"the subject $subject, only variables and IRIs")
      if (!predicate.isURI) unsupported(s"the variable predicate $predicate")
      if (predicate == RdfTypeNode) {
        if (!obj.isURI) unsupported(s"rdf:type followed by $obj, only by a class")
      } else if (obj.isLiteral) checkConstant(NodeValue.makeNode(obj))
      if (subject == obj) unsupported(s"$subject being both the subject and the object of a triple")
    })

    val attributes = triples.filter(_.getPredicate != RdfTypeNode)
    attributes.groupBy(triple => (triple.getSubject, triple.getPredicate)).foreach { case ((subject, predicate), same) =>
      if (same.size > 1) unsupported(s"several objects for the predicate $predicate of $subject")
    }

    val subjects = triples.map(_.getSubject).toSet
    attributes.filter(_.getObject.isVariable).groupBy(_.getObject).foreach { case (obj, same) =>
      if (same.size > 1 && !subjects(obj)) unsupported(
        s"joining objects. $obj is the object of several triples, so it also has to be the subject of one")
    }
  }

  private def checkVariables(query: Query, triples: Seq[Triple], filtered: Seq[String]): Unit = {
    val objects = triples.map(_.getObject).filter(_.isVariable).map(_.toString).toSet
    val subjects = triples.map(_.getSubject.toString).toSet
    val all = objects ++ subjects

    filtered.foreach(variable =>
      if (!all(variable)) unsupported(s"FILTER on $variable, which is not in any triple"))

    if (query.hasGroupBy) query.getGroupBy.getVars.asScala.map(_.toString).foreach(variable =>
      if (subjects(variable)) unsupported(s"GROUP BY $variable, which is the subject of a triple"))

    val computed = query.getGroupBy.getVars.asScala ++ query.getProject.getExprs.keySet.asScala
    query.getHavingExprs.asScala.flatMap(variablesOf).foreach(variable =>
      if (!computed.exists(_.toString == variable)) unsupported(s"HAVING on $variable, which is neither in GROUP BY nor an aggregation"))

    if (query.hasGroupBy) {
      query.getGroupBy.getVars.asScala.map(_.toString).foreach(variable =>
        if (!all(variable)) unsupported(s"GROUP BY $variable, which is not in any triple"))
      query.getAggregators.asScala.map(aggregation => partsOf(aggregation.getAggregator).last).foreach(variable =>
        if (!all(variable)) unsupported(s"aggregating $variable, which is not in any triple"))
    }

    val aliases = query.getProject.getExprs
    val sortedExpressions = Option(query.getOrderBy).toSeq.flatMap(_.asScala).map(_.expression)
    sortedExpressions.foreach {
      case aggregation: ExprAggregator if query.isDistinct && !aliases.containsValue(aggregation) =>
        unsupported("SELECT DISTINCT sorted by an aggregation which is not selected")
      case _ => // Other expressions are rejected when looking for their column
    }
    val sorted = sortedExpressions.filter(_.isVariable).map(_.asVar)
    sorted.foreach(variable => if (!all(variable.toString) && !aliases.containsKey(variable))
      unsupported(s"ORDER BY $variable, which is not in any triple"))
    sorted.filter(variable => all(variable.toString)).foreach(variable => {
      if (query.isDistinct && !query.getProjectVars.contains(variable))
        unsupported(s"SELECT DISTINCT sorted by $variable, which is not selected")
      if (query.hasGroupBy && !query.getGroupBy.getVars.contains(variable))
        unsupported(s"ORDER BY $variable, which is not in GROUP BY")
    })

    query.getProjectVars.asScala.filterNot(aliases.containsKey(_)).map(_.toString).foreach(variable =>
      if (!all(variable)) unsupported(s"selecting $variable, which is not in any triple"))
  }

  /** Checks a condition of FILTER or HAVING, and returns its variables. Those inside aggregations are checked apart */
  private def variablesOf(condition: Expr): Seq[String] = condition match {
    case and: E_LogicalAnd => variablesOf(and.getArg1) ++ variablesOf(and.getArg2)
    case or: E_LogicalOr => variablesOf(or.getArg1) ++ variablesOf(or.getArg2)
    case not: E_LogicalNot => variablesOf(not.getArg)
    case comparison: ExprFunction2 if Comparisons(comparison.getOpName) =>
      Seq(comparison.getArg1, comparison.getArg2).flatMap {
        case operand if operand.isVariable => Seq(operand.asVar.toString)
        case operand if operand.isConstant && operand.getConstant.isIRI => Nil
        case operand if operand.isConstant => checkConstant(operand.getConstant); Nil
        case _: ExprAggregator => Nil
        case operand => unsupported(s"$operand in FILTER or HAVING, only variables, constants and aggregations")
      }
    case regex: E_Regex => regex.getArgs.asScala.filter(_ != null) match {
      case Seq(variable, pattern) if variable.isVariable && pattern.isConstant && pattern.getConstant.isString =>
        checkLikePattern(pattern.getConstant.getString)
        Seq(variable.asVar.toString)
      case _ => unsupported(s"FILTER $condition, regex only takes a variable and a pattern")
    }
    case _ => unsupported(s"$condition in FILTER or HAVING, only comparisons and regex, linked by &&, || and !")
  }

  /** Patterns are those of SQL LIKE, so real regular expressions would match something else */
  private def checkLikePattern(pattern: String): Unit =
    if (!pattern.exists("%_".contains(_)) || pattern.exists("^$*+?[]|\\".contains(_)))
      unsupported(s"""the regular expression "$pattern". Use % for any characters and _ for a single one, e.g. "%text%"""")

  private def checkConstant(value: NodeValue): Unit =
    if (!value.isNumber && !value.isBoolean && !value.isString)
      unsupported(s"$value as a constant, only IRIs, numbers, booleans and strings")
}
