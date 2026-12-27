object Probe {
  val n = 1; val c = n > 0; val l = 2L
  val a = if (c) n else 2.5
  val b = List(n, 2.5)
  val m = "x" match { case "x" => n; case _ => l }
  val expected: Double = if (c) n else 2.5
  val any = Seq[Any](n, 2.5)
}
