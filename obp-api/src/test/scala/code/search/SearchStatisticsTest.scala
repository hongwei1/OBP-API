package code.search

import code.api.util.ErrorMessages.NotEnoughtSearchStatisticsResults
import com.openbankproject.commons.util.json
import org.json4s._
import org.scalatest.featurespec.AnyFeatureSpec
import org.scalatest.matchers.should.Matchers

/** The statistics answers of the warehouse search, read from an Elasticsearch response. */
class SearchStatisticsTest extends AnyFeatureSpec with Matchers {

  private val es = new elasticsearch()

  private def statisticsOf(body: String) =
    es.parseResponse(es.APIResponse(200, json.parse(body)), statsOnly = true)

  private def aggregation(count: Int) =
    s"""{"hits":{},"aggregations":{"quantity":{"count":$count,"min":1.0,"max":9.0,"avg":5.0,"sum":50.0}}}"""

  Feature("statistics of a search") {

    Scenario("are returned when there are more than nine results") {
      json.compactRender(statisticsOf(aggregation(10))) should equal(json.compactRender(json.parse(aggregation(10)) \ "aggregations"))
    }

    Scenario("are withheld when there are nine results or fewer") {
      (statisticsOf(aggregation(9)) \ "error") should equal(JString(NotEnoughtSearchStatisticsResults))
    }

    Scenario("a response without aggregations is still an error") {
      a[RuntimeException] should be thrownBy statisticsOf("""{"hits":{}}""")
    }
  }
}
