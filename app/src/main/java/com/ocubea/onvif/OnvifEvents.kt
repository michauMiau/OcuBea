package com.ocubea.onvif

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object OnvifEvents {
    val OPERATIONS = setOf(
        "GetEventProperties",
        "CreatePullPointSubscription",
        "PullMessages",
        "Unsubscribe",
        "Renew",
    )

    fun response(action: String, baseUrl: String, motionActive: Boolean): String = when (action) {
        "GetEventProperties" -> envelope(GET_EVENT_PROPERTIES_RESPONSE)
        "CreatePullPointSubscription" -> envelope(
            """
            <tev:CreatePullPointSubscriptionResponse>
              <wsnt:SubscriptionReference><wsa:Address>$baseUrl/onvif/pullpoint</wsa:Address></wsnt:SubscriptionReference>
              <wsnt:CurrentTime>${time()}</wsnt:CurrentTime>
              <wsnt:TerminationTime>${time(System.currentTimeMillis() + 60_000)}</wsnt:TerminationTime>
            </tev:CreatePullPointSubscriptionResponse>
            """.trimIndent(),
        )
        "PullMessages" -> envelope(
            """
            <tev:PullMessagesResponse>
              <wsnt:CurrentTime>${time()}</wsnt:CurrentTime>
              <wsnt:TerminationTime>${time(System.currentTimeMillis() + 60_000)}</wsnt:TerminationTime>
              ${notification("tns1:RuleEngine/CellMotionDetector/Motion", motionActive)}
              ${notification("tns1:VideoSource/MotionAlarm", motionActive)}
            </tev:PullMessagesResponse>
            """.trimIndent(),
        )
        "Unsubscribe" -> envelope("<wsnt:UnsubscribeResponse />")
        "Renew" -> envelope(
            """
            <wsnt:RenewResponse>
              <wsnt:TerminationTime>${time(System.currentTimeMillis() + 60_000)}</wsnt:TerminationTime>
              <wsnt:CurrentTime>${time()}</wsnt:CurrentTime>
            </wsnt:RenewResponse>
            """.trimIndent(),
        )
        else -> envelope("<tev:Fault />")
    }

    fun eventXAddr(baseUrl: String): String = "$baseUrl/onvif/event_service"

    private fun notification(topic: String, active: Boolean): String =
        """
        <wsnt:NotificationMessage>
          <wsnt:Topic Dialect="http://www.onvif.org/ver10/tev/topicExpression/ConcreteSet">$topic</wsnt:Topic>
          <wsnt:Message>
            <tt:Message UtcTime="${time()}" PropertyOperation="Changed">
              <tt:Source><tt:SimpleItem Name="VideoSourceToken" Value="VideoSourceToken" /></tt:Source>
              <tt:Data><tt:SimpleItem Name="State" Value="$active" /></tt:Data>
            </tt:Message>
          </wsnt:Message>
        </wsnt:NotificationMessage>
        """.trimIndent()

    private fun envelope(body: String): String =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <soap:Envelope
          xmlns:soap="http://www.w3.org/2003/05/soap-envelope"
          xmlns:tev="http://www.onvif.org/ver10/events/wsdl"
          xmlns:wsnt="http://docs.oasis-open.org/wsn/b-2"
          xmlns:wsa="http://www.w3.org/2005/08/addressing"
          xmlns:wstop="http://docs.oasis-open.org/wsn/t-1"
          xmlns:tns1="http://www.onvif.org/ver10/topics"
          xmlns:xsd="http://www.w3.org/2001/XMLSchema"
          xmlns:tt="http://www.onvif.org/ver10/schema">
          <soap:Body>$body</soap:Body>
        </soap:Envelope>
        """.trimIndent()

    private fun time(ms: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(ms))
    }

    private val GET_EVENT_PROPERTIES_RESPONSE = """
    <tev:GetEventPropertiesResponse>
      <tev:TopicNamespaceLocation>http://www.onvif.org/onvif/ver10/topics/topicns.xml</tev:TopicNamespaceLocation>
      <wsnt:FixedTopicSet>true</wsnt:FixedTopicSet>
      <wsnt:TopicSet>
        <tns1:RuleEngine>
          <CellMotionDetector>
            <Motion wstop:topic="true">
              <tt:MessageDescription IsProperty="true">
                <tt:Source><tt:SimpleItemDescription Name="VideoSourceToken" Type="tt:ReferenceToken" /></tt:Source>
                <tt:Data><tt:SimpleItemDescription Name="State" Type="xsd:boolean" /></tt:Data>
              </tt:MessageDescription>
            </Motion>
          </CellMotionDetector>
        </tns1:RuleEngine>
        <tns1:VideoSource>
          <MotionAlarm wstop:topic="true">
            <tt:MessageDescription IsProperty="true">
              <tt:Source><tt:SimpleItemDescription Name="VideoSourceToken" Type="tt:ReferenceToken" /></tt:Source>
              <tt:Data><tt:SimpleItemDescription Name="State" Type="xsd:boolean" /></tt:Data>
            </tt:MessageDescription>
          </MotionAlarm>
        </tns1:VideoSource>
      </wsnt:TopicSet>
      <wsnt:TopicExpressionDialect>http://www.onvif.org/ver10/tev/topicExpression/ConcreteSet</wsnt:TopicExpressionDialect>
      <wsnt:TopicExpressionDialect>http://docs.oasis-open.org/wsn/t-1/TopicExpression/Simple</wsnt:TopicExpressionDialect>
      <tev:MessageContentFilterDialect>http://www.onvif.org/ver10/tev/messageContentFilter/ItemFilter</tev:MessageContentFilterDialect>
      <tev:MessageContentSchemaLocation>http://www.onvif.org/onvif/ver10/schema/onvif.xsd</tev:MessageContentSchemaLocation>
    </tev:GetEventPropertiesResponse>
    """.trimIndent()
}
