package com.tesobe.obpservicekit

/**
  * A domain service runs in its own container and has no props file. Every setting is an
  * environment variable.
  */
object Env {
  def get(name: String, default: String): String = sys.env.getOrElse(name, default)

  def required(name: String): String =
    sys.env.getOrElse(name, throw new IllegalStateException(s"The environment variable $name is missing."))

  def int(name: String, default: Int): Int = sys.env.get(name).map(_.trim.toInt).getOrElse(default)
}
