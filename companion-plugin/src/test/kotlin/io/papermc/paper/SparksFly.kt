package io.papermc.paper

/** What a Paper from 1.21 on has, and the API without a server does not. */
object SparksFly {
  var isPreferred = false

  @JvmStatic fun isPluginPreferred(): Boolean = isPreferred
}
