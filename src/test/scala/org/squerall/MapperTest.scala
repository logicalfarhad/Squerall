package org.squerall

import org.junit.Assert._
import org.junit.Test

class MapperTest {

  private def idAttributeIn(template: String): String = Mapper.parseTemplate(template)._1

  private def iris(template: String): IriTemplate = Mapper.parseTemplate(template)._2

  @Test def comparesTemplatesWhateverTheirAttributes(): Unit = {
    assertEquals(iris("http://example.com/Product/{nr}"), iris("http://example.com/Product/{product}"))
    assertEquals(iris("http://example.com/{country}/{nr}"), iris("http://example.com/{land}/{id}"))
    assertNotEquals(iris("http://example.com/Product/{nr}"), iris("http://example.com/Producer/{nr}"))
    assertNotEquals(iris("http://example.com/{nr}"), iris("http://example.com/{nr}.html"))
  }

  @Test def findsTheIdInIris(): Unit = {
    val template = iris("http://example.com/item-{nr}.html")
    assertEquals(Some("9"), template.idIn("http://example.com/item-9.html"))
    assertEquals(Some("a b+c"), template.idIn("http://example.com/item-a%20b+c.html"))
    Seq("http://example.com/item-.html", "http://example.com/item-9", "http://example.com/9.html", "http://example.com/item-9/8.html")
      .foreach(iri => assertEquals(iri, None, template.idIn(iri)))
  }

  @Test def findsTheIdInTemplates(): Unit = {
    assertEquals("nr", idAttributeIn("http://example.com/{nr}"))
    assertEquals("nr", idAttributeIn("http://example.com/item-{nr}"))
    assertEquals("nr", idAttributeIn("http://example.com/item#{nr}.html"))
    assertEquals("nr", idAttributeIn("http://example.com/{nr}/details"))
    assertEquals("nr", idAttributeIn("http://example.com/{country}/{nr}"))
  }

  @Test def findsTheTypesOfNumbers(): Unit = {
    def typeOf(name: String): Option[NumberType] = NumberType.of(s"http://www.w3.org/2001/XMLSchema#$name")

    assertEquals(Some(NumberType.Integer), typeOf("integer"))
    assertEquals(Some(NumberType.Integer), typeOf("int"))
    assertEquals(Some(NumberType.Decimal), typeOf("decimal"))
    assertEquals(Some(NumberType.Double), typeOf("float"))
    assertEquals(None, typeOf("date"))
  }

  @Test def rejectsTemplatesWithoutASingleId(): Unit =
    Seq("http://example.com/nr", "http://example.com/{country}-{nr}").foreach(template =>
      try {
        Mapper.parseTemplate(template)
        fail(s"Should have been rejected: $template")
      } catch {
        case e: SquerallException => assertTrue(e.getMessage, e.getMessage.contains("exactly one attribute"))
      })
}
