package com.orynx.execution.secrets;

public interface SecretCipher {

    String decrypt(String ciphertextBase64, String ivBase64, int keyVersion);
}
