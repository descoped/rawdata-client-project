/**
 * The {@code s3} provider: topics as Avro files in an Amazon S3 bucket, on the Avro engine, through the S3 REST API
 * with no SDK: SigV4 and AWS's credential sources done in-house, on the JDK's {@code HttpURLConnection} (HTTP/1.1)
 * and {@code HttpClient} (HTTP/2, HTTP/3). Exports nothing; the provider is found through the API module's
 * {@code uses}.
 * <p>
 * The name ends in a digit: {@code s3} is the service's name.
 */
@SuppressWarnings("module") // "s3 should avoid terminal digits"
module io.descoped.rawdata.provider.s3 {
    requires io.descoped.rawdata.provider.avro;
    requires java.net.http;
    requires java.xml;
    requires com.fasterxml.jackson.databind;

    provides io.descoped.rawdata.api.RawdataClientInitializer with
            io.descoped.rawdata.provider.s3.S3RawdataClientInitializer;
}
