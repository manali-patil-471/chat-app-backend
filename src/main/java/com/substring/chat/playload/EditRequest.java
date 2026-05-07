package com.substring.chat.playload;

public class EditRequest {

    private String messageId;
    private String content;
    private String userEmail;
    private String sessionToken;

    public EditRequest(){}

    public String getMessageId(){ return messageId; }
    public void setMessageId(String messageId){ this.messageId=messageId; }

    public String getContent(){ return content; }
    public void setContent(String content){ this.content=content; }

    public String getUserEmail(){ return userEmail; }
    public void setUserEmail(String userEmail){ this.userEmail=userEmail; }

    public String getSessionToken(){ return sessionToken; }
    public void setSessionToken(String sessionToken){ this.sessionToken=sessionToken; }
}
