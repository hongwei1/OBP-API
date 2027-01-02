package code.model.dataAccess

import com.tesobe.model.UpdateBankAccount
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.{ByteArrayInputStream, ObjectInputStream, ObjectStreamClass}
import java.util.Base64

// UpdatesRequestSender puts this class on a message queue with Java serialisation, so a message can be
// written by one build and read by another, or by a consumer that was built with an earlier one.
class UpdateBankAccountSerializationTest extends AnyFlatSpec with Matchers {

  "UpdateBankAccount" should "keep the serial version that the Scala 2 build gave it" in {
    ObjectStreamClass.lookup(classOf[UpdateBankAccount]).getSerialVersionUID shouldBe -2352982517682553298L
  }

  it should "be read from a message that the Scala 2 build wrote" in {
    // UpdateBankAccount("account-1", "bank-1"), written by the class compiled with Scala 2.13.18.
    val message = Base64.getDecoder.decode(
      "rO0ABXNyACJjb20udGVzb2JlLm1vZGVsLlVwZGF0ZUJhbmtBY2NvdW5031iG3ebTvi4CAAJMAA1hY2NvdW50TnVtYmVydAASTGphdmEvbGFuZy9TdHJpbmc7TAAWYmFua05hdGlvbmFsSWRlbnRpZmllcnEAfgABeHB0AAlhY2NvdW50LTF0AAZiYW5rLTE=")

    new ObjectInputStream(new ByteArrayInputStream(message)).readObject() shouldBe
      UpdateBankAccount("account-1", "bank-1")
  }
}
