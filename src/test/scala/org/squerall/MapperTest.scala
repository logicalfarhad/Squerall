package org.squerall

import org.junit.Assert._
import org.junit.Test

class MapperTest {

  @Test def findsTheIdInTemplates(): Unit = {
    assertEquals("nr", Mapper.idAttributeIn("http://example.com/{nr}"))
    assertEquals("nr", Mapper.idAttributeIn("http://example.com/item-{nr}"))
    assertEquals("nr", Mapper.idAttributeIn("http://example.com/item#{nr}.html"))
    assertEquals("nr", Mapper.idAttributeIn("http://example.com/{nr}/details"))
    assertEquals("nr", Mapper.idAttributeIn("http://example.com/{country}/{nr}"))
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
        Mapper.idAttributeIn(template)
        fail(s"Should have been rejected: $template")
      } catch {
        case e: SquerallException => assertTrue(e.getMessage, e.getMessage.contains("exactly one attribute"))
      })
}
