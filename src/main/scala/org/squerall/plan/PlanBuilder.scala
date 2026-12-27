package org.squerall.plan

import org.apache.jena.graph.Triple
import org.apache.jena.query.{Query, QueryFactory, SortCondition}
import org.apache.jena.shared.JenaException
import org.apache.jena.sparql.algebra.op._
import org.apache.jena.sparql.algebra.{Algebra, Op}
import org.apache.jena.sparql.core.Var
import org.apache.jena.sparql.expr.{ExprAggregator, Expr => JenaExpr}
import org.squerall.SupportedFragment.unsupported
import org.squerall.{DataSource, JoinTransformation, Naming, SquerallException, SupportedFragment}

import scala.collection.JavaConverters._

/**
 * Translates SPARQL queries to plans, starting from the algebra that Jena compiles them to.
 *
 * @param findSources sources having all the (predicate, object) pairs of a star, see Mapper.findSources
 */
class PlanBuilder(findSources: (String, collection.Set[(String, String)]) => Seq[DataSource]) {

  private val patterns = new PatternPlanner(findSources)

  /**
   * @param sparql          without the TRANSFORM clause, which is not standard
   * @param transformations those declared in that clause. Those of the mappings take precedence
   */
  def build(sparql: String, transformations: Seq[JoinTransformation] = Nil): Plan = {
    val query =
      try QueryFactory.create(sparql)
      catch {
        case e: JenaException => throw new SquerallException(s"Invalid query: ${e.getMessage.trim}")
      }
    SupportedFragment.check(query)
    // Otherwise the results would include the columns that only the plan needs
    if (query.isQueryResultStar) query.setQueryResultStar(false)
    planOf(Algebra.compile(query), transformations)
  }

  private def planOf(op: Op, transformations: Seq[JoinTransformation]): Plan = {
    val aliases = aliasesOf(op)

    // HAVING and ORDER BY use the names that Jena gives to aggregations
    def variableOf(name: Var): Variable = aliases.getOrElse(name, Variable(name.getName))

    def plan(op: Op): Plan = op match {
      case Patterns(triples) => patterns.plan(triples.distinct, transformations)
      case filter: OpFilter =>
        filter.getExprs.getList.asScala.foldLeft(plan(filter.getSubOp))((input, expr) =>
          Filter(input, new ConditionBuilder(variableOf, input).build(expr)))
      case _: OpExtend | _: OpGroup => aggregate(op)
      case order: OpOrder => Sort(plan(order.getSubOp), order.getConditions.asScala.map(sortKeyOf(_, variableOf)))
      case project: OpProject => Project(plan(project.getSubOp), project.getVars.asScala.map(variableOf))
      case distinct: OpDistinct => comparable(plan(distinct.getSubOp))(_.variables) match {
        // Removing duplicates does not keep the order, so sort after it. SupportedFragment makes sure that the sorted
        // variables are selected, so they are still there
        case Project(Sort(input, keys), variables) => Sort(Distinct(Project(input, variables)), keys)
        case input => Distinct(input)
      }
      case reduced: OpReduced => plan(reduced.getSubOp) // Duplicates may be removed, but do not have to
      case slice: OpSlice if slice.getStart == Query.NOLIMIT => Limit(plan(slice.getSubOp), slice.getLength)
      case other => unsupported(s"the operator ${other.getName}")
    }

    /** Jena names the result of each aggregation, e.g. ?.0, and then extends the rows with the names of the query */
    def aggregate(op: Op, names: List[(Variable, JenaExpr)] = Nil): Plan = op match {
      case extend: OpExtend => aggregate(extend.getSubOp, extensionsOf(extend) ++ names)
      case group: OpGroup =>
        val aggregators = group.getAggregators.asScala
        val named = names.map { case (name, expr) =>
          aggregateColumn(name, aggregators.find(expr.isVariable && _.getVar == expr.asVar).getOrElse(unsupported(s"the expression $expr")))
        }
        // Not selected, only used by HAVING or ORDER BY
        val unnamed = aggregators.filterNot(aggregator => aliases.contains(aggregator.getVar))
          .map(aggregator => aggregateColumn(Variable(aggregator.getVar.getName), aggregator))
        val by = group.getGroupVars.getVars.asScala.map(variableOf)
        Aggregate(comparable(plan(group.getSubOp))(_ => by), by, named ++ unnamed)
      case other => unsupported(s"expressions over ${other.getName}")
    }

    plan(op)
  }

  /** Makes sure that duplicates of some variables can be found */
  private def comparable(plan: Plan)(variables: Plan => Seq[Variable]): Plan = {
    variables(plan).map(plan.termOf).foreach {
      case IriId(template) => IriRules.requireOneAttribute(template)
      case _ =>
    }
    plan
  }

  private def extensionsOf(extend: OpExtend): List[(Variable, JenaExpr)] = {
    val exprs = extend.getVarExprList
    exprs.getVars.asScala.toList.map(name => Variable(name.getName) -> exprs.getExpr(name))
  }

  /** What the query calls the variables of Jena. If it gives several names to the same one, any of them does */
  private def aliasesOf(op: Op): Map[Var, Variable] = op match {
    case extend: OpExtend =>
      aliasesOf(extend.getSubOp) ++ extensionsOf(extend).collect { case (name, expr) if expr.isVariable => expr.asVar -> name }
    case op: Op1 => aliasesOf(op.getSubOp)
    case _ => Map.empty
  }

  private def aggregateColumn(name: Variable, expr: ExprAggregator): AggregateColumn =
    SupportedFragment.partsOf(expr.getAggregator) match {
      case Array(function, variable) if variable.startsWith("?") =>
        AggregateColumn(name, function, Variable(Naming.omitQuestionMark(variable)))
      case _ => unsupported(s"the aggregation ${expr.getAggregator}")
    }

  private def sortKeyOf(condition: SortCondition, variableOf: Var => Variable): SortKey =
    if (condition.getExpression.isVariable)
      SortKey(variableOf(condition.getExpression.asVar), ascending = condition.getDirection != Query.ORDER_DESCENDING)
    else unsupported(s"ORDER BY ${condition.getExpression}, only variables")

  /** Triple patterns, that Jena splits in several joined blocks when there are filters in between */
  private object Patterns {
    def unapply(op: Op): Option[Seq[Triple]] = op match {
      case bgp: OpBGP => Some(bgp.getPattern.getList.asScala)
      case join: OpJoin => for (left <- unapply(join.getLeft); right <- unapply(join.getRight)) yield left ++ right
      case _ => None
    }
  }
}
