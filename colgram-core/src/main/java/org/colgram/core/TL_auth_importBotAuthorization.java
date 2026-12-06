package org.colgram.core;

/**
 * TL_auth_importBotAuthorization — MTProto request descriptor for logging into Telegram using a Bot Token.
 *
 * auth.importBotAuthorization#67a3ffca flags:# api_id:int api_hash:string bot_auth_token:string = auth.Authorization;
 */
public class TL_auth_importBotAuthorization {
    public static final int constructor = 0x67a3ff2c;

    public int flags = 0;
    public int api_id;
    public String api_hash;
    public String bot_auth_token;
}
