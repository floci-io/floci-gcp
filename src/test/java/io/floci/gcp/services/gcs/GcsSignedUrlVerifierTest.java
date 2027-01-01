package io.floci.gcp.services.gcs;

import io.floci.gcp.services.gcs.GcsSignedUrlVerifier.SignedRequest;
import io.floci.gcp.services.iam.IamPrincipalResolver;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamService.AccountKeys;
import io.floci.gcp.services.iam.model.StoredServiceAccount;
import io.vertx.core.MultiMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GcsSignedUrlVerifierTest {

    private static final String SIGNER = "test-iam-credentials@dummy-project-id.iam.gserviceaccount.com";
    private static final String PUBLIC_KEY =
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEArD8zIqyKLbX0Nq8o0Jj1qHEhHhqO3+0OP7TEFx5Vxc6PdwBoFNrfnJ"
            + "RI/S+ZaDYS1avr5Pqpp8g8+UNOMvI1VsjGM8xjTaxkVv8mmKp6pSmQstTt25pzY1exA2wv4xNWSwWNFNx2kh35+kvTQ/DF3YA9"
            + "P7pUU1sKur1PP8OoubWLFO59iy5UE5dX0O/3pjvZ2HAhSXsx2VWtB5nlrHR8FrKJNLJMEGEDSMz9yRfQaUeYCU9oDYHuiqKQ3r"
            + "CXi6C82l+3FJw5/ggJ5y7iw8MErCFSslcYQRbBVz6ZYKWkEcJhs8BG3/16bfaqNusNlDIJ99I7DmipUngF/HEulYhfrQIDAQAB";
    private static final Instant SIGNED_AT = Instant.parse("2019-02-01T09:00:00Z");
    private static final String SIGNED_QUERY = "X-Goog-Algorithm=GOOG4-RSA-SHA256"
            + "&X-Goog-Credential=test-iam-credentials%40dummy-project-id.iam.gserviceaccount.com"
            + "%2F20190201%2Fauto%2Fstorage%2Fgoog4_request"
            + "&X-Goog-Date=20190201T090000Z&X-Goog-Expires=10&";
    private static final String TEST_OBJECT_GET_SIGNATURE =
            "95e6a13d43a1d1962e667f17397f2b80ac9bdd1669210d5e08e0135df9dff4e56113485dbe429ca2266487b9d1796ebdee2d7cf682a6ef3bb9fbb4c351686fba90d7b621cf1c4eb1fdf126460dd25fa0837dfdde0a9fd98662ce60844c458448fb2b352c203d9969cb74efa4bdb742287744a4f2308afa4af0e0773f55e32e92973619249214b97283b2daa14195244444e33f938138d1e5f561088ce8011f4986dda33a556412594db7c12fc40e1ff3f1bedeb7a42f5bcda0b9567f17f65855f65071fabb88ea12371877f3f77f10e1466fff6ff6973b74a933322ff0949ce357e20abe96c3dd5cfab42c9c83e740a4d32b9e11e146f0eb3404d2e975896f74";
    private static final String BUCKET_BOUND_HOST_SIGNATURE =
            "7115a77f8c7ed1a8b74bca8b520904fca7f3bab90d69ea052687a94efd9b3a4e2a7fb7135d40e295e0a21958194c55da7e106227957c22ed6edc9d8b3d2a8133bc8af84fc9695dda8081d53f0db5ea9f28e5bfc225d78f873e9f571fd287bb7a95330e726aebd8eb4623cdb0b1a7ceb210b2ce1351b6be0191c2ad7b38f7ceb6c5ce2f98dbfb5a5a649050585e46e97f72f1f5407de657a56e34a3fdc80cdaa0598bd47f3e8af5ff22d0916b19b106890bff8c3f6587f1d3b076b16cd0ba0508607a672be33b9c75d537e15258450b43d22a21c4d528090acbb8e5bae7b31fc394e61394106ef1d6a8ed43074ab05bcec65674cd8113fb3de388da4d97e62f56";

    private final IamService iamService = mock(IamService.class);
    private final GcsSignedUrlVerifier verifier =
            new GcsSignedUrlVerifier(iamService, new IamPrincipalResolver(null, null, null));

    @BeforeEach
    void registerGooglesTestSigner() throws Exception {
        PublicKey key = KeyFactory.getInstance("RSA")
                .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(PUBLIC_KEY)));
        when(iamService.findServiceAccount(SIGNER)).thenReturn(Optional.of(new StoredServiceAccount()));
        when(iamService.publicKeys(eq(SIGNER), any()))
                .thenReturn(Optional.of(new AccountKeys("1", Map.of("key", key))));
    }

    // The tests below are Google's shared V4 signing cases, signed with the private half of PUBLIC_KEY (Apache-2.0):
    // https://github.com/googleapis/conformance-tests/blob/905d67f4ecd6d0a172d369bbe5b4762f79edca49/storage/v1/v4_signatures.json
    // Cases that repeat another one's method, URL and headers are left out, and so is "Universe domain with virtual
    // hosted style": its URL is virtual-hosted while its signature covers the path-style /test-bucket/test-object.

    @Test
    void simpleGet() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                TEST_OBJECT_GET_SIGNATURE);

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void simplePut() {
        SignedRequest request = request("PUT", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                "8adff1d4285739e31aa68e73767a46bc5511fde377497dbe08481bf5ceb34e29cc9a59921748d8ec3dd4085b7e9b7772a952afedfcdaecb3ae8352275b8b7c867f204e3db85076220a3127a8a9589302fc1181eae13b9b7fe41109ec8cdc93c1e8bac2d7a0cc32a109ca02d06957211326563ab3d3e678a0ba296e298b5fc5e14593c99d444c94724cc4be97015dbff1dca377b508fa0cb7169195de98d0e4ac96c42b918d28c8d92d33e1bd125ce0fb3cd7ad2c45dae65c22628378f6584971b8bf3945b26f2611eb651e9b6a8648970c1ecf386bb71327b082e7296c4e1ee2fc0bdd8983da80af375c817fb1ad491d0bc22c0f51dba0d66e2cffbc90803e47");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void postForResumableUploads() {
        SignedRequest request = request("POST", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host%3Bx-goog-resumable", Map.of("x-goog-resumable", "start"),
                "4a6d39b23343cedf4c30782aed4b384001828c79ffa3a080a481ea01a640dea0a0ceb58d67a12cef3b243c3f036bb3799c6ee88e8db3eaf7d0bdd4b70a228d0736e07eaa1ee076aff5c6ce09dff1f1f03a0d8ead0d2893408dd3604fdabff553aa6d7af2da67cdba6790006a70240f96717b98f1a6ccb24f00940749599be7ef72aaa5358db63ddd54b2de9e2d6d6a586eac4fe25f36d86fc6ab150418e9c6fa01b732cded226c6d62fc95b72473a4cc55a8257482583fe66d9ab6ede909eb41516a8690946c3e87b0f2052eb0e97e012a14b2f721c42e6e19b8a1cd5658ea36264f10b9b1ada66b8ed5bf7ed7d1708377ac6e5fe608ae361fb594d2e5b24c54");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void otherExpirationAndTimestamp() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY.replace("20190201", "20190301").replace("Expires=10", "Expires=20")
                        + "X-Goog-SignedHeaders=host", Map.of(),
                "9669ed5b10664dc594c758296580662912cf4bcc5a4ba0b6bf055bcbf6f34eed7bdad664f534962174a924741a0c273a4f67bc1847cef20192a6beab44223bd9d4fbbd749c407b79997598c30f82ddc269ff47ec09fa3afe74e00616d438df0d96a7d8ad0adacfad1dc3286f864d924fe919fb0dce45d3d975c5afe8e13af2db9cc37ba77835f92f7669b61e94c6d562196c1274529e76cfff1564cc2cad7d5387dc8e12f7a5dfd925685fe92c30b43709eee29fa2f66067472cee5423d1a3a4182fe8cea75c9329d181dc6acad7c393cd04f8bf5bc0515127d8ebd65d80c08e19ad03316053ea60033fd1b1fd85a69c576415da3bf0a3718d9ea6d03e0d66f0");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, Instant.parse("2019-03-01T09:00:00Z")));
    }

    @Test
    void otherBucketAndObject() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket2/test-object2",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                "36e3d58dfd3ec1d2dd2f24b5ee372a71e811ffaa2162a2b871d26728d0354270bc116face87127532969c4a3967ed05b7309af741e19c7202f3167aa8c2ac420b61417d6451442bb91d7c822cd17be8783f01e05372769c88913561d27e6660dd8259f0081a71f831be6c50283626cbf04494ac10c394b29bb3bce74ab91548f58a37118a452693cf0483d77561fc9cac8f1765d2c724994cca46a83517a10157ee0347a233a2aaeae6e6ab5e204ff8fc5f54f90a3efdb8301d9fff5475d58cd05b181affd657f48203f4fb133c3a3d355b8eefbd10d5a0a5fd70d06e9515460ad74e22334b2cba4b29cae4f6f285cdb92d8f3126d7a1479ca3bdb69c207d860");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void slashesInObjectNameStayLiteral() {
        SignedRequest request = request("GET",
                "https://storage.googleapis.com/test-bucket/path/with/slashes/under_score/amper%26sand/file.ext",
                SIGNED_QUERY + "X-Goog-SignedHeaders=header%2Fname%2Fwith%2Fslash%3Bhost",
                Map.of("header/name/with/slash", "should-be-encoded"),
                "2a9a82e84e39f5d2c0d980514db17f8c3dece473c9a5743d54e8453f9811927b1b99ce548c534cababd8fa339183e75b410e12e32a4c72f5ff176e95651fabed0072e59e7e236eb7e26f52c0ce599db1c47ae07af1a98d20872b6fde23432c0a5fcf4fb2dda735169198c80cd5cc51be9904f7e5eef2cc489ff44ac5697c529e4b34ac08709a7d2e425619377212c64561ed8b4d2fcb70a26e4f9236f995ab4658d240ac85c7a353bae6b2d39d5fc0716afa435a1f6e100db5504612b5e610db370623ab4b8eba3c03c98f23dcb4b9ffd518f2212abb2f93649d25385d71603d470cff0b7631adb9d0849d38609dedb3097761c8f47ec0d57777bb063611c05b");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void leadingSlashOfObjectNameIsKept() {
        SignedRequest request = request("GET",
                "https://storage.googleapis.com/test-bucket//path/with/slashes/under_score/amper%26sand/file.ext",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                "2db8b70e3f85b39be7824f6d02be31af2e6a2eb63f6bb41254851f7ef51bdad8963a9d2b254f8379c1780c8e6898be002d4100a0abd3d45f1437687fed65d15dd237c3a6f3c399c64ffd4e4cea7ef1c2f0391d35ecbeeaf3e3148d23c6f24c839cfcd92c1496332f5bfbbf1ed1e957eb45fad57df24828c96cf243eec23fba014d277c22a572708beb355888c5a8c0047cb3015d7f62cc90285676e7e34626fd0ce9ba5e0da39fc3de0035cc3ad120c46cb73db87246ae123f7a342c235e9480bd7d7e00c13b1e1bb7be5e2bce74d59a53505172463b48aefeedb48281d90874aa4177c881d3596ed1067f02eaac13d810a7aed234c41978b1394d0ce3662f76");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void simpleHeaders() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=bar%3Bfoo%3Bhost", Map.of("bar", "BAR-value",
                        "foo", "foo-value"),
                "68ecd3b008328ed30d91e2fe37444ed7b9b03f28ed4424555b5161980531ef87db1c3a5bc0265aad5640af30f96014c94fb2dba7479c41bfe1c020eb90c0c6d387d4dd09d4a5df8b60ea50eb6b01cdd786a1e37020f5f95eb8f9b6cd3f65a1f8a8a65c9fcb61ea662959efd9cd73b683f8d8804ef4d6d9b2852419b013368842731359d7f9e6d1139032ceca75d5e67cee5fd0192ea2125e5f2955d38d3d50cf116f3a52e6a62de77f6207f5b95aaa1d7d0f8a46de89ea72e7ea30f21286318d7eba0142232b0deb3a1dc9e1e812a981c66b5ffda3c6b01a8a9d113155792309fd53a3acfd054ca7776e8eec28c26480cd1e3c812f67f91d14217f39a606669d");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void headersWithColons() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=bar%3Bfoo%3Bhost", Map.of("bar", "2023-02-10T03:",
                        "foo", "2023-02-10T02:00:00Z"),
                "30b831c18b5cdef6dceaa476a395a28d80002ad70b4419af8fd63eaad02c2fbb4b4829b3a4e33e7796a9ce92735498dfc20e0fbc177172f7c8ab6a07736512c7c923ef2f28a2e72d727fd61ca89495c9e62d51b93a2f7061451240c909ed8d05a7bcf616c1ad90fa5cdbc27c4724dec6b29db04129b32402db4ddf7b5b554724481bfdbf41cb24c3c6b9e33bb411c864077d6a19a750a90eb5ad9370d2b171df2813c9a864b40b2ee215ae9790d7916155de863708aa5121bca42e4695def5322f3726f8e1a7ec56da7a1a4f6b959253513a10f7edf6594c02340021b8cc709b0177ec6bb127fc2fb705f508bde045ed94603471c19c1c6af165f559a3c4741b");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void headersAreTrimmedAndCollapsed() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=collapsed%3Bhost%3Bleading%3Btabs%3Btrailing",
                Map.of("collapsed", "abc    def",
                        "leading", "    xyz",
                        "trailing", "abc    ",
                        "tabs", "\tabc\t\t\t\tdef\t"),
                "75d77a3ed2d9b74ff7e1e23b2fd7cc714ad4cc32518c65f3a8197827cd87d302623bab990cf2ff3a633bfaae69b6c2d897add78c105aa68411229610421c4239579add4aff6bdbd5067a0fd61c3aa0029d7de0f8ae88fa3458fa70f875e841d6df9598597d9012b9f848c6857e08f2704ca2f332c71738490ffdda2ed928f9340549d7295745725062d28dc1696eab7cb3b88ac4fd445e951423f645d680a60dd8033d65b65f4c10286f59f4258dbb2bcf36a76ffdd40574104cbbf0b76901c24df5854f24c42e9192fcedc386d85704fec6a6bad3a5201e1fb6c491a4c43371b0913420743580daf3504e99204c6ec894b4d70cd27bc60c3fe2850e8bf3ed22");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void headerWithMultipleInlineValues() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host%3Bmultiple", Map.of("multiple", " xyz ,  abc, def  , xyz   "),
                "5cc113735625341f59c7203f0c2c9febc95ba6af6b9c38814f8e523214712087dc0996e4960d273ae1889f248ac1e58d4d19cb3a69ad7670e9a8ca1b434e878f59339dc7006cf32dfd715337e9f593e0504371839174962a08294586e0c78160a7aa303397888c8350637c6af3b32ac310886cc4590bfda9ca561ee58fb5b8ec56bc606d2ada6e7df31f4276e9dcb96bcaea39dc2cd096f3fad774f9c4b30e317ad43736c05f76831437f44e8726c1e90d3f6c9827dc273f211f32fc85658dfc5d357eb606743a6b00a29e519eef1bebaf9db3e8f4b1f5f9afb648ad06e60bc42fa8b57025056697c874c9ea76f5a73201c9717ea43e54713ff3502ff3fc626b");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void customerSuppliedEncryptionKey() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host%3Bx-goog-encryption-algorithm%3Bx-goog-encryption-key"
                        + "%3Bx-goog-encryption-key-sha256",
                Map.of("x-goog-encryption-algorithm", "AES256",
                        "x-goog-encryption-key", "key",
                        "x-goog-encryption-key-sha256", "key-hash"),
                "278a1c5a3bad248637054a047014760353942433955871031ed08f515b54588654ad033e91f046ab202b68673030e117d1b786c325e870238b035ba75b3feed560a17aff9bab6bddebd4a31a52cb68b214e27d3b0bd886502c6b36b164306fe88b5a07c6063592afe746b2a5d205dbe90dd5386b94f0a78f75d9f53ee884e18f476e8fc2eb1dd910ce0b4ae1f5d7b09876ef9bf983f539c028429e14bad3c75dbd4ed1ae37856f6d6f8a1805eaf8b52a0d6fc993902e4c1ee8de477661f7b67c3663000474cb00e178189789b2a3ed6bd21b4ade684fca8108ac4dd106acb17f5954d045775f7aa5a98ebda5d3075e11a8ea49c64c6ad1481e463e8c9f11f704");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void listObjects() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                "6dbe94f8e52b2b8a9a476b1c857efa474e09944e2b52b925800316e094a7169d8dbe0df9c0ac08dabb22ac7e827470ceccd65f5a3eadba2a4fb9beebfe37f0d9bb1e552b851fa31a25045bdf019e507f5feb44f061551ef1aeb18dcec0e38ba2e2f77d560a46eaace9c56ed9aa642281301a9d848b0eb30749e34bc7f73a3d596240533466ff9b5f289cd0d4c845c7d96b82a35a5abd0c3aff83e4440ee6873e796087f43545544dc8c01afe1d79c726696b6f555371e491980e7ec145cca0803cf562c38f3fa1d724242f5dea25aac91d74ec9ddd739ff65523627763eaef25cd1f95ad985aaf0079b7c74eb5bcb2870a9b137a7b2c8e41fbe838c95872f75b");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void queryParameterEncoding() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host&aA0%C3%A9%2F%3D%25-_.~=~%20._-%25%3D%2F%C3%A90Aa", Map.of(),
                "0e4f289c28626a32af95d78f5a0d2c75e5f0bef1cfe5035a532a8185e3ad45b1d5e8ad5ae0fb1898420e40a1576479861c6579db7e3b28ef8386160995ac1374be85e780ac3dfcc62538e9b2e2c51555950fb6fd0d7ecc509d3ccd9c02af5a6c6eb930d21a7383792300eb50a093a597c1da2a290ed56b01844251f8271d0d5e61fc3f4273a0c26f80e061c06124d93346ea1c50388e3fe73494c05ac27a54caedc04d1476c276c7602554e4cc1933e41df31ea523f4009e879c92333f98b4313755470d7e400bbbde9f5bef36f40b2a1c4a85edbd62aaa84a516e3df055d5d3f575b9ea0f1c24f057240852d9e618403e1dd2cd0fa7fc16b071b07322172256");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void queryParameterOrdering() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-Meta-Foo=bar&X-Goog-SignedHeaders=host&prefix=%2Ffoo", Map.of(),
                "a07745e1b3d59b85cbe11aa766df72c22468959e7217615dccb7f030234f66b60b37e480f30725ed51f29816362ca8286c619ebb66448ff1d370be2a4a48aacf20d3d2d6200ed17341a5791baf2ee5cd9c2823adacc6264f66c8a54fa887e1bce3c55cf78fb2f6a52618cf09d6f945f63d148052a7b66a75e075ff5065828a806b84bdc49a42399be7483225c720d5e18a6160f79d815f433e7921694fe1d041099851793c2581db0e5ca503cfb566e414f900ceede5f9b22030edd32ab20b6f7f9fb2afba89098b9364e03397c03a94eac3a140c99979b8786844fb4f6c62c1985378939dd1bbaea8e41b9100dda85a27733171cc78d96ee362ea2c3432f4d8");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void headerOrdering() {
        SignedRequest request = request("GET", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host%3Bx-goog-date", Map.of("x-goog-date", "20190201T090000Z"),
                "55a28435997457f1498291e878fd39c5f321973057d2541886020fdfd212b1467d9eeffdc70951ea952d634cb4193e657ed5b7860c46d37f7d904774680a16e518aa9dff273e8441d6893de615eb592e3113d682ad64a87eb0e0c48df17c30f899e7f940ba230530b30f725ab9ec38789682413752de6a026ae69dd858843100645f3ec986aed618d229f8844d378e0e66e907ede6dff7aac56723f51eb830e8877a56100c86a876173424602abefe6c22b6540a2b36634860b2e89137f297cca8f080bdf3433a9d614c5ab2ec84f65412b45516b30500886a2300f23c3423ae0e91546e3471ee08d06894bddc76203a418d46f35bf0b4574f7b24a693fb046c");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void signedPayloadHashReplacesUnsignedPayload() {
        SignedRequest request = request("PUT", "https://storage.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host%3Bx-goog-content-sha256%3Bx-testcasemetadata-payload-value",
                Map.of("x-goog-content-sha256", "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b982",
                        "x-testcasemetadata-payload-value", "hello"),
                "3e5a9669e9aa162888dff1553d24c159bad4f16d444987f6a1b26d8ad0cb7927f15bfaf79c205324d2138fd1f62edb255430c77a03c0d6e9601399e2519014f9e1a7051d9be735cde530022c84602b1c4c25c86cb1e1584489e49d511c9a618a1a8443af31626ca5b2ad105eda1e4499f52b4043f3c1a3bd40c06c0cae36bb19a50ed8671e5d2cdbb148a196ce5a8c14d6970c08225da293e1ef400c92e7a3d5ba0a29ad0893827c96b203a04b04ebd51929bf99b323beba93097dfee700ee2c1bd97013779e5c8f156e56175d4d07e453b2eb0d616086f9f4753dde63507efe88b0dec29c872d25d9465f07778b16b532814148c578ee7e64ed8437006fa551");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void virtualHostedStyle() {
        SignedRequest request = request("GET", "https://test-bucket.storage.googleapis.com/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                "06c633ea060b0eda81ee58dd3337b01b0d243a44f18cb03ec948861f533a129e579c7fd4c856d187f1c7b86e5715ea0abf6a1c6ba32b69274d22b1b0406df6847dc87f0d289fe8dc0682351574849b8b13e4b66922f39441af96becb73ea4c56cd5e3eeb30bc91fe84e8bd205adca8639253bdb65b2fcaf2598a230c6d8f6d8177c9e58a61b6e826767f594056b490184d676897c4bbedc15d6fbf08c3fa82a406c62e74db661e6c5d7d3ced29e0619ee719dce4b8136360345b8dce120b9f1debd511c8dac3e6d874ee05bfda8c8f1c4fedd0c07fc6d98f5f18a349bb204d8ff401402a025194e2792df8a09282141157e4ca51d26a8d0d142a01c805321911");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void httpBucketBoundHostname() {
        SignedRequest request = request("GET", "http://mydomain.tld/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                BUCKET_BOUND_HOST_SIGNATURE);

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void httpsBucketBoundHostname() {
        SignedRequest request = request("GET", "https://mydomain.tld/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                BUCKET_BOUND_HOST_SIGNATURE);

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void localhostSignedWithoutItsPort() {
        SignedRequest request = request("GET", "http://localhost:8080/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                "66c8c0371ca7d933a0d50f110abdf4fc7e3e379329134f272ebe4aa8100ccd5f21cd56ca5ccffae5ed36c8d6840e7cac80c2e7d786cd85b10d0faea34cddf09d2e7eb7f5c7c53934e4bf8f5cd654bc3c1b5ee9e3f8ca2189cd225b445bb866563fc4bd0d0b4d116111655611d12ec18f2d854fd7142d9afcc977dbd8f6d0524e4170506abf2b119bbe00d17697321d225162fabddb4ddae77781b4f3277a6b6fccfeb47d70b88537e5efb416001274aaeb1535b5aae757c997edc66d03898a5d08f767313d018d10992981d00e2a18ed9a6839b8a1ac7b3be1cab2e9511ba91e14a786443b59e9f21e1ae74a2c60106180646a764531fbe1fcd9c1e40550e56e");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void explicitDefaultPort() {
        SignedRequest request = request("GET", "https://storage.googleapis.com:443/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                TEST_OBJECT_GET_SIGNATURE);

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void otherGoogleApisHost() {
        SignedRequest request = request("GET", "https://xyz.googleapis.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                "53b20003ff2c552b3194a6bccc25024663662392554b3334e989e2704f3a0308455eaacf45c335a78c0186a5cf8eef78bf5781a7267465d28a35c9e1291f87ff340e9ee40b3b9bdce70561bf000887ce38ccd7d2445a8749453960a8f11d37576dfd5942f92d6f4527bbeffb90526b5de9653b6ca16136e9f19bcb65d984ddaf22c4ade45d6a168bb4752a43de33ab121206f50d994612824407711bff720cb1b207b61b613c44c85d3ce16dc4fc6eba24e494e176b0780d0ab85a800b13fcbf31434ddf51992efae1efde330ebda0617d1c20078ef22a4f10a7bcbed961237442d9a8db78d7aeb777a4994b50efdd41e07c4966e912a30f92a7426f207e9545");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    @Test
    void universeDomain() {
        SignedRequest request = request("GET", "https://storage.domain.com/test-bucket/test-object",
                SIGNED_QUERY + "X-Goog-SignedHeaders=host", Map.of(),
                "8cd0d479a88fb7d791a2dcc8fc5b5f020ca817eeef5b5a5cb3260eb63cf47ecd271faa238d0fa31efca35bc2a9244bd122178c520749f922c0235726a5a6be099bf4f33a0d54187eee2e0208964c2a13104b03e235cdeb4f07b3eb566b8a33259cf7540a3fe823be601ace2a54a79acd6834cb646380c4cfc7ef0fd95d3ebbc1f97d840f6fe1dceed4269ecb4e91ff7e6633f38adab82049a965968367b9e7c362cec868d804bd42abbb6d2e837ce5d45ee9e1d92c7acc09623acaae3df6128ca15f9f80bb6543944e8c997f691c35113b9e9f44e86fd343524343b08dd8f887685588acc103e0b432f24912e7e1c63e086aeed1890e41b75beb64164fe6bfcf");

        assertEquals(Optional.of(SIGNER), verifier.verify(request, SIGNED_AT));
    }

    private static SignedRequest request(String method, String url, String query, Map<String, String> headers,
            String signature) {
        URI target = URI.create(url);
        return new SignedRequest(method, target.getScheme(), target.getHost(), target.getPort(), target.getRawPath(),
                query + "&X-Goog-Signature=" + signature, MultiMap.caseInsensitiveMultiMap().addAll(headers));
    }
}
