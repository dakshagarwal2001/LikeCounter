package com.glitchcraft.likecounter;

import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PostLikeService {
    private final JdbcClient jdbcClient;

    public PostLikeService(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public Optional<PostResponse> getPost(String postId) {
        return jdbcClient.sql("SELECT id, title, like_count FROM posts WHERE id = :postId")
                .param("postId", postId)
                .query((rs, rowNum) -> new PostResponse(
                        rs.getString("id"),
                        rs.getString("title"),
                        rs.getInt("like_count")
                ))
                .optional();
    }

    @Transactional
    public LikeResponse likePost(String postId, String userId) {
        int rowsInserted = jdbcClient.sql("""
                        INSERT INTO post_likes (post_id, user_id)
                        VALUES (:postId, :userId)
                        ON CONFLICT (post_id, user_id) DO NOTHING
                        """)
                .param("postId", postId)
                .param("userId", userId)
                .update();

        if (rowsInserted > 0) {
            jdbcClient.sql("UPDATE posts SET like_count = like_count + 1 WHERE id = :postId")
                    .param("postId", postId)
                    .update();
        }

        return new LikeResponse(postId, userId, rowsInserted > 0, false);
    }

    @Transactional
    public LikeResponse unlikePost(String postId, String userId) {
        int rowsDeleted = jdbcClient.sql("""
                        DELETE FROM post_likes
                        WHERE post_id = :postId AND user_id = :userId
                        """)
                .param("postId", postId)
                .param("userId", userId)
                .update();

        if (rowsDeleted > 0) {
            jdbcClient.sql("UPDATE posts SET like_count = GREATEST(like_count - 1, 0) WHERE id = :postId")
                    .param("postId", postId)
                    .update();
        }

        return new LikeResponse(postId, userId, false, rowsDeleted > 0);
    }
}
