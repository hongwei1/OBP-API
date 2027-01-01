object Probe {
  val n = 1; val c = n > 0; val l = 2L
  val a = if (c) n else 2.5
  val b = List(n, 2.5)
  val m = "x" match { case "x" => n; case _ => l }
  val expected: Double = if (c) n else 2.5
  val any = Seq[Any](n, 2.5)
}
object Probe2 {
  val n = Probe.n; val b = collection.mutable.ListBuffer[Int]()
  val v1 = if (n > 0) "a"
  def v2 = if (n > 0) "a" else if (n > 1) "b"
  val v3 = s"${if (n > 0) "a"}"
  val v4 = Map[String, Any]("a" -> (if (n > 0) 1))
  val v5 = List(1).map(i => if (i > 0) i)
  val v6 = n match { case 1 => if (n > 0) "a"; case _ => () }
  def no1(): Unit = if (n > 0) b.addOne(1)
  def no2(): Int = { if (n > 0) b += 1; 3 }
  def no3(): Unit = { no1(); if (n > 0) b += 1 else if (n > 1) b += 2 }
  val no4 = if (n > 0) println("a")
  while (b.size > 9) if (n > 0) b.clear()
}
