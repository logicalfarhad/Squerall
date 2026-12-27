package org.squerall

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{NoSuchFileException, Paths, Files => JavaFiles}

object Files {

  /** @param what kind of file, for the errors */
  def read(path: String, what: String): String =
    try new String(JavaFiles.readAllBytes(Paths.get(path)), UTF_8)
    catch {
      case _: NoSuchFileException => throw new SquerallException(s"The $what file '$path' does not exist")
      case e: IOException => throw new SquerallException(s"Cannot read the $what file '$path': ${e.getMessage}", e)
    }
}
